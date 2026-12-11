package io.base14.scout.core

import io.base14.scout.core.bridge.BridgeCodec
import io.base14.scout.core.bridge.ForwardedLog
import io.base14.scout.core.bridge.ForwardedMetric
import io.base14.scout.core.export.ScoutLogLevel
import io.base14.scout.core.platform.InMemoryKeyValueStore
import io.base14.scout.core.platform.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `beforeSend` against a local OTLP/JSON sink: every span, log and metric goes
 * through it exactly once, with everything it will be exported with.
 */
class BeforeSendSimulationTest {
    private lateinit var sink: OtlpSink
    private lateinit var cacheDir: File

    @BeforeTest
    fun start() {
        sink = OtlpSink()
        cacheDir = Files.createTempDirectory("scout-before-send").toFile()
    }

    @AfterTest
    fun stop() {
        sink.close()
        cacheDir.deleteRecursively()
    }

    private fun launch(
        store: KeyValueStore = InMemoryKeyValueStore(),
        offline: Boolean = false,
        beforeSend: ((String, MutableMap<String, Any>) -> Boolean)?,
    ) = ScoutCore(
        config = ScoutConfig(
            serviceName = "before-send-sim",
            endpoint = sink.baseUrl,
            sessionSampleRate = 100.0,
            exportIntervalSeconds = 1,
            metricExportIntervalSeconds = 1,
            offlineBufferEnabled = offline,
            beforeSend = beforeSend,
        ),
        store = store,
        httpClient = HttpClient(CIO),
        cacheDirPath = cacheDir.absolutePath,
    )

    @Test
    fun attributesAddedAtSpanEndGoThroughTheFilter() {
        val scout = launch { _, attrs ->
            attrs.remove("secret")
            attrs["url.full"]?.let { attrs["url.full"] = it.toString().substringBefore("?") }
            true
        }
        scout.beginSpan("http.request", mapOf("marker" to "end-attrs", "url.full" to "https://api/x?token=t1"))!!
            .end(attributes = mapOf("secret" to "s3cr3t", "url.full" to "https://api/x?code=c2", "http.response.status_code" to 200))
        scout.forceFlush()
        sink.awaitSpan("end-attrs", "http.request")

        val span = sink.span("end-attrs", "http.request")
        assertFalse("secret" in span, "end attribute removed by the filter: $span")
        assertEquals("https://api/x", span["url.full"])
        assertEquals("200", span["http.response.status_code"])
    }

    @Test
    fun aStartedSpanIsFilteredOnceAtEndWithStartAndEndAttributes() {
        val calls = CopyOnWriteArrayList<Map<String, Any>>()
        val scout = launch { name, attrs ->
            if (attrs["marker"] == "once") calls += HashMap(attrs)
            // Decide on an end attribute: drop failed calls.
            !(name == "http.request" && attrs["http.response.status_code"] == 500)
        }
        scout.beginSpan("http.request", mapOf("marker" to "once", "call" to "ok"))!!
            .end(attributes = mapOf("http.response.status_code" to 200))
        scout.beginSpan("http.request", mapOf("marker" to "once", "call" to "failed"))!!
            .end(attributes = mapOf("http.response.status_code" to 500))
        scout.forceFlush()
        sink.awaitSpan("once", "http.request")
        sink.settle()

        assertEquals(2, calls.size, "one call per span, at end: $calls")
        assertTrue(calls.all { "call" in it && "http.response.status_code" in it }, "start and end attributes together: $calls")
        assertEquals(listOf("ok"), sink.spans("once", "http.request").map { it["call"] })
    }

    @Test
    fun endingASpanTwiceFiltersAndExportsItOnce() {
        val calls = CopyOnWriteArrayList<String>()
        val scout = launch { name, attrs ->
            if (attrs["marker"] == "twice") calls += name
            true
        }
        val span = scout.beginSpan("http.request", mapOf("marker" to "twice"))!!
        span.end(attributes = mapOf("http.response.status_code" to 200))
        span.end(attributes = mapOf("http.response.status_code" to 500))
        scout.forceFlush()
        sink.awaitSpan("twice", "http.request")
        sink.settle()

        assertEquals(listOf("http.request"), calls.toList())
        assertEquals(listOf("200"), sink.spans("twice", "http.request").map { it["http.response.status_code"] })
    }

    @Test
    fun aDroppedSpanIsNotExportedFromTheOfflineBufferEither() {
        val scout = launch(offline = true) { _, attrs -> attrs["drop"] != true }
        scout.beginSpan("http.request", mapOf("marker" to "offline"))!!.end(attributes = mapOf("drop" to true))
        scout.emitSpan("probe", mapOf("marker" to "offline"))
        scout.forceFlush()
        sink.awaitSpan("offline", "probe")
        sink.settle()
        assertTrue(sink.spans("offline", "http.request").isEmpty())
    }

    @Test
    fun aDroppedScreenStillParentsItsSpansInOneTrace() {
        val scout = launch { name, attrs -> !(name == "screen_view" && attrs["screen.name"] == "Checkout") }
        val screen = scout.beginScreen("screen_view", mapOf("marker" to "screen", "screen.name" to "Checkout"))!!
        scout.emitSpan("user_interaction", mapOf("marker" to "screen", "tap" to "1"))
        scout.emitSpan("user_interaction", mapOf("marker" to "screen", "tap" to "2"))
        screen.end()
        scout.forceFlush()
        sink.awaitSpan("screen", "user_interaction")
        sink.settle()

        assertTrue(sink.spans("screen", "screen_view").isEmpty(), "the screen itself is dropped")
        val taps = sink.spans("screen", "user_interaction")
        assertEquals(2, taps.size)
        assertEquals(1, taps.map { it["@traceId"] }.toSet().size, "both taps share the screen's trace: $taps")
        val screenSpanId = screen.traceparent.split("-")[2]
        assertTrue(taps.all { it["@parentSpanId"] == screenSpanId }, "both taps keep the screen as parent: $taps")
    }

    @Test
    fun logsGoThroughTheFilterWithAnEditableMessage() {
        val seen = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()
        val scout = launch { name, attrs ->
            if (attrs["marker"] == "log") seen += name to HashMap(attrs)
            attrs.remove("user.email")
            attrs["log.message"] = attrs["log.message"].toString().replace(Regex("\\S+@\\S+"), "<email>")
            attrs["drop"] != true
        }
        scout.log(ScoutLogLevel.WARNING, "payment failed for a@b.com", mapOf("marker" to "log", "user.email" to "a@b.com"))
        scout.log(ScoutLogLevel.INFO, "dropped", mapOf("marker" to "log", "drop" to true))
        scout.forceFlush()
        sink.awaitLog("log")
        sink.settle()

        val logs = sink.logs("log")
        assertEquals(1, logs.size, "the dropped log is not exported: $logs")
        val log = logs.single()
        assertEquals("payment failed for <email>", log["@body"])
        assertEquals("WARNING", log["@severityText"])
        assertFalse("user.email" in log)
        assertFalse("log.message" in log, "the filter's message key is not exported as an attribute")
        assertFalse("log.severity" in log)
        assertEquals("log", seen.first().first)
        assertEquals("WARNING", seen.first().second["log.severity"])
        assertTrue("session.id" in seen.first().second, "the filter sees the attributes the log is exported with")
    }

    @Test
    fun forwardedLogsGoThroughTheFilter() {
        val scout = launch { _, attrs ->
            attrs.remove("card.last4")
            attrs["drop"] != "yes"
        }
        scout.ingestForwardedLogs(
            BridgeCodec.encodeLogs(
                listOf(
                    ForwardedLog(scope = "flutter", body = "kept", attributes = mapOf("marker" to "fwd-log", "card.last4" to "4242")),
                    ForwardedLog(scope = "flutter", body = "gone", attributes = mapOf("marker" to "fwd-log", "drop" to "yes")),
                ),
            ),
        )
        scout.forceFlush()
        sink.awaitLog("fwd-log")
        sink.settle()

        val logs = sink.logs("fwd-log")
        assertEquals(listOf("kept"), logs.map { it["@body"] })
        assertFalse("card.last4" in logs.single())
    }

    @Test
    fun metricsGoThroughTheFilter() {
        val names = CopyOnWriteArrayList<String>()
        val scout = launch { name, attrs ->
            if (attrs["marker"] == "metric") names += name
            attrs.remove("user.email")
            name != "dropped.gauge"
        }
        scout.emitGauge("kept.gauge", 1.0, "1", mapOf("marker" to "metric", "user.email" to "a@b.com"))
        scout.emitGauge("dropped.gauge", 2.0, "1", mapOf("marker" to "metric"))
        scout.ingestForwardedMetrics(
            BridgeCodec.encodeMetrics(
                listOf(
                    ForwardedMetric(name = "fwd.kept", value = 3.0, attributes = mapOf("marker" to "metric", "user.email" to "a@b.com")),
                    ForwardedMetric(name = "dropped.gauge", value = 4.0, attributes = mapOf("marker" to "metric")),
                ),
            ),
        )
        scout.forceFlush()
        sink.awaitMetric("metric")
        sink.settle()

        assertEquals(listOf("kept.gauge", "dropped.gauge", "fwd.kept", "dropped.gauge"), names.toList())
        val points = sink.metrics("metric")
        assertEquals(2, points.size, "dropped points are not exported: $points")
        assertTrue(points.none { "user.email" in it })
    }

    @Test
    fun aResurrectedScreenIsSentAsFilteredWhenSaved() {
        val store = InMemoryKeyValueStore()
        val filter: (String, MutableMap<String, Any>) -> Boolean = { _, attrs ->
            attrs.remove("user.email")
            true
        }
        // The app dies on this screen: it is never ended.
        launch(store, beforeSend = filter).beginScreen("screen_view", mapOf("marker" to "resurrect", "user.email" to "a@b.com"))

        launch(store, beforeSend = filter).resurrectRootSpan()
        sink.awaitSpan("resurrect", "screen_view")
        val root = sink.span("resurrect", "screen_view")
        assertEquals("true", root["scout.resurrected"])
        assertFalse("user.email" in root)
    }

    @Test
    fun aResurrectedScreenCanBeDropped() {
        val store = InMemoryKeyValueStore()
        val filter: (String, MutableMap<String, Any>) -> Boolean = { name, _ -> name != "screen_view" }
        launch(store, beforeSend = filter).beginScreen("screen_view", mapOf("marker" to "resurrect-drop"))

        val next = launch(store, beforeSend = filter)
        next.resurrectRootSpan()
        next.emitSpan("probe", mapOf("marker" to "resurrect-drop"))
        next.forceFlush()
        sink.awaitSpan("resurrect-drop", "probe")
        sink.settle()
        assertTrue(sink.spans("resurrect-drop", "screen_view").isEmpty())
    }

    @Test
    fun theSavedScreenIsFilteredWithItsLiveAttributeTypes() {
        val store = InMemoryKeyValueStore()
        val types = CopyOnWriteArrayList<String>()
        val filter: (String, MutableMap<String, Any>) -> Boolean = { _, attrs ->
            if (attrs["marker"] == "resurrect-types") types += "${attrs["count"]?.let { it::class.simpleName }}"
            attrs["drop"] != true
        }
        launch(store, beforeSend = filter)
            .beginScreen("screen_view", mapOf("marker" to "resurrect-types", "drop" to true, "count" to 3L))

        val next = launch(store, beforeSend = filter)
        next.resurrectRootSpan()
        next.emitSpan("probe", mapOf("marker" to "resurrect-types"))
        next.forceFlush()
        sink.awaitSpan("resurrect-types", "probe")
        sink.settle()
        assertTrue(sink.spans("resurrect-types", "screen_view").isEmpty(), "dropped on the same Boolean the live span had")
        assertEquals("Long", types.first(), "the filter sees the type the live span had: $types")
    }

    @Test
    fun theScreenSavedForResurrectionIsFilteredBeforeItIsStored() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store) { _, attrs ->
            attrs.remove("user.email")
            true
        }
        scout.setUser("u1", mapOf("user.email" to "a@b.com"))
        scout.beginScreen("screen_view", mapOf("marker" to "at-rest", "screen.name" to "Checkout"))

        val saved = store.getString("scout.active_root")!!
        assertFalse("a@b.com" in saved, "nothing the filter removes is kept on the device: $saved")
        assertTrue("Checkout" in saved)
    }

    @Test
    fun aScreenTheFilterDropsIsNotSavedForResurrection() {
        val store = InMemoryKeyValueStore()
        launch(store) { name, _ -> name != "screen_view" }.beginScreen("screen_view", mapOf("marker" to "not-saved"))
        assertNull(store.getString("scout.active_root"))
    }

    @Test
    fun scoutCalledFromInsideTheFilterIsDroppedNotRecursed() {
        lateinit var scout: ScoutCore
        scout = launch { name, attrs ->
            // An app logging through a helper that forwards to Scout.
            scout.log(ScoutLogLevel.DEBUG, "filtering $name", mapOf("marker" to "reentrant-inner"))
            scout.emitSpan("inner_span", mapOf("marker" to "reentrant-inner"))
            attrs["marker"] != "never"
        }
        scout.emitSpan("outer", mapOf("marker" to "reentrant"))
        scout.log(ScoutLogLevel.INFO, "outer log", mapOf("marker" to "reentrant"))
        scout.forceFlush()
        sink.awaitSpan("reentrant", "outer")
        sink.awaitLog("reentrant")
        sink.settle()

        assertTrue(sink.spans("reentrant-inner").isEmpty(), "emitted from inside the filter: dropped")
        assertTrue(sink.logs("reentrant-inner").isEmpty())
    }

    @Test
    fun aFilterThatThrowsDropsTheItem() {
        val scout = launch { _, attrs ->
            check(attrs["boom"] != true) { "app bug" }
            true
        }
        scout.emitSpan("thrown", mapOf("marker" to "throw", "boom" to true))
        scout.beginSpan("thrown.later", mapOf("marker" to "throw"))!!.end(attributes = mapOf("boom" to true))
        scout.log(ScoutLogLevel.INFO, "thrown log", mapOf("marker" to "throw", "boom" to true))
        scout.emitGauge("thrown.gauge", 1.0, "1", mapOf("marker" to "throw", "boom" to true))
        scout.emitSpan("probe", mapOf("marker" to "throw"))
        scout.forceFlush()
        sink.awaitSpan("throw", "probe")
        sink.settle()

        assertEquals(listOf("probe"), sink.spans("throw").map { it["@name"] })
        assertTrue(sink.logs("throw").isEmpty())
        assertTrue(sink.metrics("throw").isEmpty())
    }

    @Test
    fun withoutAFilterEverythingIsExportedUnchanged() {
        val scout = launch(beforeSend = null)
        scout.beginSpan("http.request", mapOf("marker" to "none"))!!.end(attributes = mapOf("http.response.status_code" to 200))
        scout.log(ScoutLogLevel.INFO, "plain", mapOf("marker" to "none"))
        scout.emitGauge("plain.gauge", 1.0, "1", mapOf("marker" to "none"))
        scout.forceFlush()
        sink.awaitSpan("none", "http.request")
        sink.awaitLog("none")
        sink.awaitMetric("none")

        assertEquals("200", sink.span("none", "http.request")["http.response.status_code"])
        val log = sink.logs("none").single()
        assertEquals("plain", log["@body"])
        assertNull(log["log.message"])
    }
}
