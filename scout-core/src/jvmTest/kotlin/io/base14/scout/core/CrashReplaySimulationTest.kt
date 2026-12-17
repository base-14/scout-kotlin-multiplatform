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

    private fun launch(store: KeyValueStore) =
        ScoutCore(
            config =
            ScoutConfig(
                serviceName = "crash-sim",
                endpoint = sink.baseUrl,
                sessionSampleRate = 100.0,
                exportIntervalSeconds = 1,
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
