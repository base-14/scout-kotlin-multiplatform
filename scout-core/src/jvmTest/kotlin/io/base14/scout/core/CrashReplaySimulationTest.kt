package io.base14.scout.core

import io.base14.scout.core.platform.InMemoryKeyValueStore
import io.base14.scout.core.platform.KeyValueStore
import io.base14.scout.core.semantics.ScoutAttributes
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A persisted JVM crash replays in the shape the RUM crash view opens and symbolicates. */
class CrashReplaySimulationTest {
    private lateinit var sink: OtlpSink
    private lateinit var cacheDir: File

    @BeforeTest
    fun start() {
        sink = OtlpSink()
        cacheDir = Files.createTempDirectory("scout-crash").toFile()
    }

    @AfterTest
    fun stop() {
        sink.close()
        cacheDir.deleteRecursively()
    }

    private fun launch(
        store: KeyValueStore,
        exportIntervalSeconds: Int = 1,
        beforeSend: ((String, MutableMap<String, Any>) -> Boolean)? = null,
    ) = ScoutCore(
        config =
        ScoutConfig(
            serviceName = "crash-sim",
            endpoint = sink.baseUrl,
            sessionSampleRate = 100.0,
            exportIntervalSeconds = exportIntervalSeconds,
            beforeSend = beforeSend,
        ),
        store = store,
        httpClient = HttpClient(CIO),
        cacheDirPath = cacheDir.absolutePath,
    )

    /** KSCrash's report store returns `report.timestamp` as ISO 8601 with microseconds. */
    private fun kscrashTimestamp(epochMillis: Long) =
        java.time.Instant.ofEpochMilli(epochMillis).toString().removeSuffix("Z").let {
            if ('.' in it) "${it}000Z" else "$it.000000Z"
        }

    @Test
    fun jvmCrashWithoutAMessageIsNamedByItsType() {
        val store = InMemoryKeyValueStore()
        launch(store).persistCrash(
            mapOf(
                "marker" to "npe",
                ScoutAttributes.ERROR_TYPE to "java.lang.NullPointerException",
                ScoutAttributes.ERROR_MESSAGE to "java.lang.NullPointerException",
                ScoutAttributes.ERROR_STACK_TRACE to "java.lang.NullPointerException\n\tat a.b(SourceFile:1)",
            ),
        )
        val next = launch(store)
        next.replayPendingCrash()
        next.forceFlush()
        sink.awaitSpan("npe", "native_crash")
        assertEquals("java.lang.NullPointerException", sink.span("npe", "native_crash")[ScoutAttributes.CRASH_REASON])
    }

    @Test
    fun replayCountsTheReportsItFoundAndFindsNoneTheSecondTime() {
        val store = InMemoryKeyValueStore()
        launch(store).persistCrash(
            mapOf(
                "marker" to "count",
                ScoutAttributes.ERROR_TYPE to "java.lang.IllegalStateException",
                ScoutAttributes.ERROR_MESSAGE to "boom",
            ),
        )
        val next = launch(store)
        assertEquals(1, next.replayPendingCrashes())
        assertEquals(0, next.replayPendingCrashes())
    }

    private val pendingDir get() = File(cacheDir, "scout_pending_crash")

    private fun pendingReports() = pendingDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().size

    private fun awaitNoPendingReports() {
        val deadline = System.currentTimeMillis() + 10_000
        while (pendingReports() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(0, pendingReports(), "the report is deleted once its export is confirmed")
    }

    private fun persistBoom(store: KeyValueStore, marker: String) =
        launch(store).persistCrash(
            mapOf(
                "marker" to marker,
                ScoutAttributes.ERROR_TYPE to "java.lang.IllegalStateException",
                ScoutAttributes.ERROR_MESSAGE to "boom",
            ),
        )

    @Test
    fun replayedCrashStaysSavedUntilAFlushConfirmsItsExport() {
        val store = InMemoryKeyValueStore()
        persistBoom(store, "kept")

        // This launch replays the report, then dies before any flush confirms the export.
        assertEquals(1, launch(store, exportIntervalSeconds = 60).replayPendingCrashes())
        assertEquals(1, pendingReports(), "nothing confirmed the export yet")

        // The next launch sends it again, under the same id; its flush confirms it.
        val next = launch(store)
        assertEquals(1, next.replayPendingCrashes())
        next.forceFlush()
        sink.awaitSpan("kept", "native_crash")
        awaitNoPendingReports()
        val sent = sink.spans("kept", "native_crash")
        assertEquals(1, sent.size, "the launch that died sent nothing")
        assertEquals(sent.single()[ScoutAttributes.ERROR_ID], sent.single()["crash.report_id"])
        assertEquals(0, launch(store).replayPendingCrashes())
    }

    @Test
    fun aReportSentAgainKeepsItsId() {
        val store = InMemoryKeyValueStore()
        persistBoom(store, "again")

        // Sent by the periodic export, but the launch died before its flush confirmed it.
        val first = launch(store)
        first.replayPendingCrashes()
        sink.awaitSpan("again", "native_crash")
        assertEquals(1, pendingReports())

        val next = launch(store)
        next.replayPendingCrashes()
        next.forceFlush()
        awaitNoPendingReports()
        val ids = sink.spans("again", "native_crash").map { it["crash.report_id"] }
        assertEquals(2, ids.size)
        assertEquals(1, ids.toSet().size, "both copies carry one report id: $ids")
        assertEquals(ids.first(), sink.spans("again", "native_crash").first()[ScoutAttributes.ERROR_ID])
    }

    @Test
    fun aFailedExportKeepsTheReportForTheNextLaunch() {
        val store = InMemoryKeyValueStore()
        persistBoom(store, "offline")
        sink.status = 503
        val scout = launch(store)
        scout.replayPendingCrashes()
        scout.forceFlush()
        sink.awaitSpan("offline", "native_crash")
        sink.settle()
        assertEquals(1, pendingReports(), "an export that failed confirms nothing")

        sink.status = 200
        val next = launch(store)
        assertEquals(1, next.replayPendingCrashes())
        next.forceFlush()
        awaitNoPendingReports()
    }

    @Test
    fun aReportTheFilterDropsIsDeletedAtOnce() {
        val store = InMemoryKeyValueStore()
        persistBoom(store, "dropped")
        val scout = launch(store, beforeSend = { name, _ -> name != "native_crash" })
        assertEquals(1, scout.replayPendingCrashes())
        assertEquals(0, pendingReports(), "nothing will be sent, so nothing waits for a flush")
    }

    @Test
    fun replaySavedDeletesOnlyWhatTheConfirmingFlushCovers() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store, exportIntervalSeconds = 60)
        val deleted = java.util.concurrent.CopyOnWriteArrayList<String>()
        assertTrue(scout.replaySaved(emit = { scout.emit("native_crash", mapOf("marker" to "a")) }, delete = { deleted += "a" }))
        assertFalse(scout.replaySaved(emit = {}, delete = { deleted += "unsent" }))
        assertEquals(listOf("unsent"), deleted.toList())
        scout.forceFlush()
        sink.awaitSpan("a", "native_crash")
        val deadline = System.currentTimeMillis() + 10_000
        while ("a" !in deleted && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("unsent", "a"), deleted.toList())
    }

    @Test
    fun replayContextIsKeptUntilForgotten() {
        val store = InMemoryKeyValueStore()
        val first = launch(store)
        assertEquals(mapOf("screen.name" to "Checkout"), first.replayContext("r1") { mapOf("screen.name" to "Checkout") })

        // A later launch: the process before it was another one, but the report keeps its context.
        val later = launch(store)
        assertEquals(mapOf("screen.name" to "Checkout"), later.replayContext("r1") { mapOf("screen.name" to "Home") })
        later.forgetReplayContext("r1")
        assertEquals(mapOf("screen.name" to "Home"), later.replayContext("r1") { mapOf("screen.name" to "Home") })
    }

    @Test
    fun jvmCrashReplaysAsNativeCrashWithItsStack() {
        val store = InMemoryKeyValueStore()
        val stack = "java.lang.IllegalStateException: boom\n\tat a.b.c.d(SourceFile:12)"
        launch(store).persistCrash(
            mapOf(
                "marker" to "jvm",
                ScoutAttributes.ERROR_TYPE to "java.lang.IllegalStateException",
                ScoutAttributes.ERROR_MESSAGE to "boom",
                ScoutAttributes.ERROR_STACK_TRACE to stack,
                ScoutAttributes.CRASH_THREAD_NAME to "main",
            ),
        )

        val next = launch(store)
        next.replayPendingCrash()
        next.forceFlush()
        sink.awaitSpan("jvm", "native_crash")

        val span = sink.span("jvm", "native_crash")
        assertEquals("jvm_exception", span[ScoutAttributes.CRASH_TYPE])
        assertEquals("java.lang.IllegalStateException: boom", span[ScoutAttributes.CRASH_REASON])
        assertEquals(stack, span[ScoutAttributes.CRASH_STACK_TRACE])
        assertEquals(stack, span[ScoutAttributes.ERROR_STACK_TRACE])
        assertEquals("main", span[ScoutAttributes.CRASH_THREAD_NAME])
        assertEquals("android", span[ScoutAttributes.ERROR_SOURCE_TYPE])
        assertEquals("unhandled", span[ScoutAttributes.ERROR_HANDLING])
        assertTrue(sink.spans("jvm", "app_crash").isEmpty(), "one crash must be one span")
    }

    @Test
    fun metricKitCopyOfAnInProcessCrashIsAbsorbedOnce() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val crashedAt = System.currentTimeMillis() - 60_000
        scout.recordInProcessCrash(kscrashTimestamp(crashedAt), "1400", 11)

        // A later launch reads the store again: the record survives the process.
        val later = launch(store)
        val begin = crashedAt - 30_000
        val end = crashedAt + 30_000
        assertFalse(later.absorbMetricKitCopy(begin, end, "1401", 11, null), "another build is not a copy")
        assertFalse(later.absorbMetricKitCopy(begin, end, "1400", 6, null), "another signal is not a copy")
        assertTrue(later.absorbMetricKitCopy(begin, end, "1400", 11, null))
        assertFalse(later.absorbMetricKitCopy(begin, end, "1400", 11, null), "one crash absorbs one report")
    }

    @Test
    fun watchdogKillIsNeverAbsorbed() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val crashedAt = System.currentTimeMillis() - 60_000
        scout.recordInProcessCrash(kscrashTimestamp(crashedAt), "1400", null)
        val watchdog = "Namespace FRONTBOARD, Code 0x8badf00d"
        assertFalse(scout.absorbMetricKitCopy(crashedAt - 1_000, crashedAt + 1_000, "1400", 9, watchdog))
        assertTrue(scout.absorbMetricKitCopy(crashedAt - 1_000, crashedAt + 1_000, "1400", 11, null))
    }
}
