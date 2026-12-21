package io.base14.scout.core

import io.base14.scout.core.platform.InMemoryKeyValueStore
import io.base14.scout.core.platform.KeyValueStore
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * One hang, one anr: the watchdog's in-process report is exported at once, and the OS's later
 * report of the same hang (Android exit info, iOS MetricKit) is recognised as a copy.
 */
class HangDedupeSimulationTest {
    private lateinit var sink: OtlpSink

    private lateinit var cacheDir: java.io.File

    @BeforeTest
    fun start() {
        sink = OtlpSink()
        cacheDir = java.nio.file.Files.createTempDirectory("scout-hang").toFile()
    }

    @AfterTest
    fun stop() {
        sink.close()
        cacheDir.deleteRecursively()
    }

    private fun launch(
        store: KeyValueStore,
        endpoint: String = sink.baseUrl,
        clock: () -> Long = System::currentTimeMillis,
        processFacts: ProcessFacts? = ProcessFacts(pid = 5151),
        offline: Boolean = false,
    ) = ScoutCore(
        config =
        ScoutConfig(
            serviceName = "hang-sim",
            endpoint = endpoint,
            sessionSampleRate = 100.0,
            // Long enough that only the forced flush can export within the test.
            exportIntervalSeconds = 60,
            offlineBufferEnabled = offline,
        ),
        store = store,
        httpClient = HttpClient(CIO),
        platformResourceAttributes = emptyMap(),
        cacheDirPath = if (offline) cacheDir.absolutePath else null,
        clock = clock,
        processFacts = processFacts,
        markerStore = store,
    )

    private fun awaitTrue(cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(cond())
    }

    @Test
    fun theWatchdogAnrIsExportedAtOnceAndAbsorbsTheOsKillOfThatHang() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "hang"))
        scout.flushAfterInProcessAnr(start, 5_000)
        sink.awaitSpan("hang", ScoutSpans.ANR)

        // The next launch: exit info's REASON_ANR, 8 s after the watchdog reported.
        val next = launch(store)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"t\"") == true }
        assertFalse(next.anrExitAlreadyReported(start - 600_000), "an earlier kill is another hang")
        assertTrue(next.anrExitAlreadyReported(start + 13_000))
        assertFalse(next.anrExitAlreadyReported(start + 13_000), "one hang absorbs one kill")
    }

    @Test
    fun theOsKillOfTheSameProcessIsAbsorbedAfterALongDialog() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "dialog"))
        scout.flushAfterInProcessAnr(start, 5_000, pid = 4242)
        sink.awaitSpan("dialog", ScoutSpans.ANR)

        // The ANR dialog waited 8 minutes before the OS killed the process (seen on an emulator).
        val next = launch(store)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"p\":4242") == true }
        assertFalse(next.anrExitAlreadyReported(start + 485_000, pid = 777), "another process's kill")
        assertTrue(next.anrExitAlreadyReported(start + 485_000, pid = 4242))
    }

    @Test
    fun theDeliveryCallbackRunsOnceTheHangIsOutOrWhenNothingIsSent() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        val delivered = java.util.concurrent.CountDownLatch(1)
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "callback"))
        scout.flushAfterInProcessAnr(start, 5_000, 4242) { delivered.countDown() }
        assertTrue(delivered.await(10, java.util.concurrent.TimeUnit.SECONDS))

        scout.setEnabled(false)
        var settled = false
        scout.flushAfterInProcessAnr(start, 5_000, 4242) { settled = true }
        assertTrue(settled, "disabled: nothing to deliver, nothing to keep")
    }

    @Test
    fun aRecoveredHangDoesNotAbsorbALaterFatalAnrOfTheSameProcess() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "recovered"))
        scout.flushAfterInProcessAnr(start, 5_000, pid = 4242)
        scout.markInProcessHangRecovered()
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"r\":") == true }
        assertFalse(launch(store).anrExitAlreadyReported(start + 300_000, pid = 4242))
    }

    @Test
    fun hangsOfEarlierProcessesArePrunedSoAReusedPidFindsNone() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "pruned"))
        scout.flushAfterInProcessAnr(start, 5_000, pid = 4242)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"p\":4242") == true }
        // The next launch (pid 5151) reads its exit records, then prunes.
        val next = launch(store)
        next.pruneInProcessHangs(currentPid = 5151)
        // Much later, a process that got pid 4242 again is killed for an ANR.
        assertFalse(next.anrExitAlreadyReported(start + 3_600_000, pid = 4242))
    }

    @Test
    fun aSecondaryProcessNeitherPrunesNorUsesUpTheMainProcesssHangs() {
        val store = InMemoryKeyValueStore()
        val main = launch(store)
        val start = System.currentTimeMillis() - 5_000
        main.emitSpan(ScoutSpans.ANR, mapOf("marker" to "main-hang"))
        main.flushAfterInProcessAnr(start, 5_000, pid = 4242)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"p\":4242") == true }

        val service = launch(store, processFacts = null)
        service.pruneInProcessHangs(currentPid = 6161)
        assertFalse(service.anrExitAlreadyReported(start + 10_000, pid = 4242))
        assertTrue(store.getString("scout.in_process_hangs")!!.contains("\"p\":4242"), "the main process's hang is kept")
        assertTrue(launch(store).anrExitAlreadyReported(start + 10_000, pid = 4242))
    }

    @Test
    fun withTheOfflineBufferTheExportedHangIsRecorded() = assertBufferedHangRecorded(sink.baseUrl, "buffered-sent")

    /** Written to the buffer before the upload is tried, so a later launch delivers it. */
    @Test
    fun withTheOfflineBufferAHangWhoseUploadFailedIsRecordedToo() = assertBufferedHangRecorded("http://127.0.0.1:9", "buffered-kept")

    private fun assertBufferedHangRecorded(
        endpoint: String,
        marker: String,
    ) {
        val store = InMemoryKeyValueStore()
        val scout = launch(store, endpoint = endpoint, offline = true)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to marker))
        scout.flushAfterInProcessAnr(start, 5_000, pid = 4242)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"p\":4242") == true }
        assertTrue(launch(store).anrExitAlreadyReported(start + 13_000, pid = 4242))
    }

    @Test
    fun aWatchdogAnrThatNeverLeftTheDeviceDoesNotHideTheOsReport() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store, endpoint = "http://127.0.0.1:9")
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "lost"))
        scout.flushAfterInProcessAnr(start, 5_000)
        Thread.sleep(2_000)
        assertFalse(launch(store).anrExitAlreadyReported(start + 13_000))
    }

    @Test
    fun aMetricKitHangTheWatchdogSawIsDroppedOthersAreKept() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store)
        val start = System.currentTimeMillis() - 5_000
        scout.emitSpan(ScoutSpans.ANR, mapOf("marker" to "mk"))
        scout.flushAfterInProcessAnr(start, 5_000)
        awaitTrue { store.getString("scout.in_process_hangs")?.contains("\"t\"") == true }

        val later = launch(store)
        assertFalse(later.absorbMetricKitHang(start - 30_000, start + 30_000, 400), "a short hang the watchdog never saw")
        assertTrue(later.absorbMetricKitHang(start - 30_000, start + 30_000, 7_300))
        assertFalse(later.absorbMetricKitHang(start - 30_000, start + 30_000, 7_300), "one hang absorbs one report")
    }

    @Test
    fun aMetricKitReportIsChargedToTheSessionRunningWhenItHappened() {
        val store = InMemoryKeyValueStore()
        var now = System.currentTimeMillis()
        val crashed = launch(store, clock = { now })
        val crashedSession = crashed.sessionId
        val crashedAt = now + 60_000
        now += 2 * 60 * 60_000L
        // Delivered by a launch hours later, in a session of its own.
        val delivering = launch(store, clock = { now })
        assertNotEquals(crashedSession, delivering.sessionId)

        val narrow = delivering.metricKitSessionAttrs(crashedAt, crashedAt + 60_000)
        assertEquals(crashedSession, narrow[ScoutAttributes.SESSION_ID])
        assertEquals("crash_time", narrow[ScoutAttributes.CRASH_SESSION_SOURCE])

        // An exit record's time (Android exit info) is placed the same way.
        assertEquals(crashedSession, delivering.sessionAttrsAt(crashedAt)[ScoutAttributes.SESSION_ID])
        val uncovered = delivering.sessionAttrsAt(crashedAt - 24 * 60 * 60_000L)
        assertEquals(null, uncovered[ScoutAttributes.SESSION_ID])
        assertEquals("delivery", uncovered[ScoutAttributes.CRASH_SESSION_SOURCE])

        val dayLong = delivering.metricKitSessionAttrs(crashedAt, crashedAt + 24 * 60 * 60_000L)
        assertEquals(null, dayLong[ScoutAttributes.SESSION_ID], "the delivering session is kept")
        assertEquals("delivery", dayLong[ScoutAttributes.CRASH_SESSION_SOURCE])
    }
}
