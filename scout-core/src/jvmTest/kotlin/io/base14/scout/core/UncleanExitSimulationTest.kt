package io.base14.scout.core

import io.base14.scout.core.platform.InMemoryKeyValueStore
import io.base14.scout.core.platform.KeyValueStore
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `app_unclean_exit`: a death in the foreground that no crash handler reported. */
class UncleanExitSimulationTest {
    private lateinit var sink: OtlpSink
    private lateinit var cacheDir: File
    private val facts = ProcessFacts(pid = 4242, processName = "app", bootMillis = 1_000_000, appBuild = "7", osBuild = "22A1")

    @BeforeTest
    fun start() {
        sink = OtlpSink()
        cacheDir = Files.createTempDirectory("scout-unclean").toFile()
    }

    @AfterTest
    fun stop() {
        sink.close()
        cacheDir.deleteRecursively()
    }

    private fun launch(
        store: KeyValueStore,
        enabled: Boolean = true,
        processFacts: ProcessFacts? = facts,
        markerStore: KeyValueStore = store,
        sampleRate: Double = 100.0,
    ) = ScoutCore(
        config =
        ScoutConfig(
            serviceName = "unclean-sim",
            endpoint = sink.baseUrl,
            sessionSampleRate = sampleRate,
            exportIntervalSeconds = 1,
            enabled = enabled,
        ),
        store = store,
        httpClient = HttpClient(CIO),
        platformResourceAttributes = emptyMap(),
        cacheDirPath = cacheDir.absolutePath,
        clock = System::currentTimeMillis,
        processFacts = processFacts,
        markerStore = markerStore,
    )

    /** Marker writes are off the caller's thread; a process "dies" once they landed. */
    private fun ScoutCore.settle() = apply { runBlocking { awaitMarkerWrites() } }

    /** A process that came to the foreground on a screen and was killed there. */
    private fun dieInForeground(
        store: KeyValueStore,
        sampleRate: Double = 100.0,
    ): ScoutCore {
        val scout = launch(store, sampleRate = sampleRate)
        scout.markForeground()
        scout.beginScreen("screen_view", mapOf(ScoutAttributes.SCREEN_NAME to "Checkout"))
        scout.addBreadcrumb("navigation", "Checkout")
        return scout.settle()
    }

    private fun ScoutCore.reportUncleanExit(marker: String) {
        setSessionAttributes(mapOf("marker" to marker))
        takeUncleanExit()?.let { emitUncleanExit(it, "low_memory") }
        settle()
        forceFlush()
    }

    @Test
    fun aDeathInTheForegroundIsOneUncleanExitInTheSessionThatDied() {
        val store = InMemoryKeyValueStore()
        val crashed = dieInForeground(store)
        val crashedSession = crashed.sessionId

        val next = launch(store)
        next.reportUncleanExit("killed")
        sink.awaitSpan("killed", ScoutSpans.APP_UNCLEAN_EXIT)

        val span = sink.span("killed", ScoutSpans.APP_UNCLEAN_EXIT)
        assertEquals(crashedSession, span[ScoutAttributes.SESSION_ID])
        assertEquals(crashedSession, span[ScoutAttributes.CRASH_PREVIOUS_SESSION_ID])
        assertEquals("unclean_termination", span[ScoutAttributes.CRASH_TYPE])
        assertEquals("session_marker", span[ScoutAttributes.CRASH_STATUS])
        assertEquals("Checkout", span[ScoutAttributes.CRASH_LAST_SCREEN])
        assertEquals("low_memory", span[ScoutAttributes.CRASH_OS_REASON_NAME])
        assertNotNull(span[ScoutAttributes.CRASH_STARTED_AT])
        assertNotNull(span[ScoutAttributes.CRASH_TIMESTAMP])
        assertTrue(span[ScoutAttributes.BREADCRUMBS]!!.contains("Checkout"))
        assertTrue(sink.spans("killed", ScoutSpans.APP_CRASH).isEmpty(), "not a crash")
        assertFalse(ScoutSpans.APP_UNCLEAN_EXIT in ScoutSpans.ERROR_CLASS)
    }

    @Test
    fun aSecondDeathInAResumedSessionIsReportedToo() {
        val store = InMemoryKeyValueStore()
        val first = dieInForeground(store).sessionId
        // The next launch resumes the session (same id), reports it, and dies in the foreground too.
        val next = launch(store)
        next.reportUncleanExit("first")
        Thread.sleep(5)
        next.markForeground()
        next.settle()
        val second = launch(store).takeUncleanExit()
        assertEquals(first, second?.sessionId, "a second death in the same session")
    }

    @Test
    fun oneDeathIsNeverReportedTwice() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        val marker = store.getString("scout.foreground_since")!!
        launch(store).reportUncleanExit("once")
        // The marker's removal never landed (killed right after the report).
        store.putString("scout.foreground_since", marker)
        assertNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aDeathInAHangTheWatchdogReportedIsNotAlsoAnUncleanExit() {
        val store = InMemoryKeyValueStore()
        val dying = dieInForeground(store)
        // Before Android 11: the OS killed it for the ANR; no exit record says so.
        dying.emitSpan(ScoutSpans.ANR, mapOf("marker" to "hung"))
        dying.flushAfterInProcessAnr(System.currentTimeMillis() - 5_000, 5_000, pid = facts.pid)
        awaitHangSaved(store)
        assertNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aDeathAfterTheHangRecoveredIsStillAnUncleanExit() {
        val store = InMemoryKeyValueStore()
        val dying = dieInForeground(store)
        dying.emitSpan(ScoutSpans.ANR, mapOf("marker" to "recovered"))
        dying.flushAfterInProcessAnr(System.currentTimeMillis() - 5_000, 5_000, pid = facts.pid)
        awaitHangSaved(store)
        dying.markInProcessHangRecovered()
        assertNotNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aHangReportedWhenItEndsDoesNotHideALaterDeath() {
        // iOS reports a hang once it is over: recovered before its record is saved.
        val store = InMemoryKeyValueStore()
        val dying = dieInForeground(store)
        dying.emitSpan(ScoutSpans.ANR, mapOf("marker" to "ended"))
        dying.flushAfterInProcessAnr(System.currentTimeMillis() - 8_000, 7_000, pid = facts.pid)
        dying.markInProcessHangRecovered()
        awaitHangSaved(store)
        assertNotNull(launch(store).takeUncleanExit())
    }

    private fun awaitHangSaved(store: KeyValueStore) {
        val deadline = System.currentTimeMillis() + 10_000
        while (store.getString("scout.in_process_hangs")?.contains("\"p\":4242") != true) {
            check(System.currentTimeMillis() < deadline) { "hang not saved" }
            Thread.sleep(50)
        }
    }

    @Test
    fun anUnsampledDeadSessionSendsNothing() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store, sampleRate = 0.0)
        val next = launch(store)
        next.reportUncleanExit("unsampled")
        next.emitSpan("probe", mapOf("marker" to "unsampled"))
        sink.settle()
        assertTrue(sink.spans("unsampled", ScoutSpans.APP_UNCLEAN_EXIT).isEmpty())
    }

    @Test
    fun theMarkerIsUsedUpEvenWhenThisLaunchStaysInTheBackground() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        assertNotNull(launch(store).takeUncleanExit())
        assertNull(launch(store).settle().takeUncleanExit(), "reported once")
    }

    @Test
    fun goingToTheBackgroundIsACleanExit() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store).apply { markBackground() }.settle()
        assertNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aSecondaryProcessNeverTakesWritesOrClearsTheMarker() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        val service = launch(store, processFacts = null)
        service.markForeground()
        service.markBackground()
        assertNull(service.settle().takeUncleanExit())
        assertNotNull(launch(store).takeUncleanExit(), "still there for the main process")
    }

    @Test
    fun theMarkerLivesInItsOwnStore() {
        val store = InMemoryKeyValueStore()
        val markers = InMemoryKeyValueStore()
        launch(store, markerStore = markers).apply { markForeground() }.settle()
        assertNull(store.getString("scout.foreground_since"))
        assertNotNull(markers.getString("scout.foreground_since"))
        assertNotNull(launch(store, markerStore = markers).takeUncleanExit())
    }

    @Test
    fun aRebootOrAnUpdateSinceTheDeathIsNoUncleanExit() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        assertNull(launch(store, processFacts = facts.copy(bootMillis = facts.bootMillis!! + 3_600_000)).takeUncleanExit())
        dieInForeground(store)
        assertNull(launch(store, processFacts = facts.copy(appBuild = "8")).takeUncleanExit())
    }

    @Test
    fun aProcessRunUnderADebuggerIsNoUncleanExit() {
        val store = InMemoryKeyValueStore()
        launch(store, processFacts = facts.copy(debugged = true)).apply { markForeground() }.settle()
        assertNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aJvmCrashReplayedThisLaunchIsNotAlsoAnUncleanExit() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store).persistCrash(mapOf(ScoutAttributes.ERROR_TYPE to "java.lang.IllegalStateException"))
        val next = launch(store)
        next.replayPendingCrash()
        assertNull(next.takeUncleanExit())
    }

    @Test
    fun anNdkCrashDrainedThisLaunchIsNotAlsoAnUncleanExit() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        val next = launch(store)
        next.markCrashReported(System.currentTimeMillis())
        assertNull(next.takeUncleanExit())
    }

    @Test
    fun aKsCrashReportDrainedThisLaunchIsNotAlsoAnUncleanExit() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        val next = launch(store)
        next.recordInProcessCrash(System.currentTimeMillis().toString(), "1", 11)
        assertNull(next.takeUncleanExit())
    }

    @Test
    fun aCrashOfAnEarlierProcessDoesNotCoverThisDeath() {
        val store = InMemoryKeyValueStore()
        launch(store).markCrashReported(System.currentTimeMillis() - 60_000)
        dieInForeground(store)
        assertNotNull(launch(store).takeUncleanExit())
    }

    @Test
    fun aLaunchThatStartsDisabledKeepsTheMarkerForTheFirstEnabledPoint() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store)
        // The disabled stretch starts after the death, never in the same millisecond.
        Thread.sleep(5)
        val disabled = launch(store, enabled = false)
        disabled.markForeground()
        disabled.markBackground()
        assertNull(disabled.settle().takeUncleanExit())
        // Never enabled: the next launch still finds it.
        val later = launch(store, enabled = false)
        later.setEnabled(true)
        assertNotNull(later.takeUncleanExit())
    }

    @Test
    fun turningRumOffEndsTheSessionOnPurpose() {
        val store = InMemoryKeyValueStore()
        dieInForeground(store).apply { setEnabled(false) }.settle()
        assertNull(launch(store).takeUncleanExit())
    }

    @Test
    fun enablingInTheForegroundStartsWatchingThisProcess() {
        val store = InMemoryKeyValueStore()
        val scout = launch(store, enabled = false)
        scout.markForeground()
        scout.setEnabled(true)
        scout.settle()
        assertNotNull(launch(store).takeUncleanExit())
    }

    /**
     * State as the last release (scout-core 0.1.13) left it: a persisted session, breadcrumbs,
     * a screen root and a pending JVM crash, but no foreground marker, hang list or session
     * history. The first launch after the upgrade reports the crash and nothing else.
     */
    @Test
    fun theFirstLaunchAfterAnUpgradeFromThePreviousReleaseHasNoFalseSignals() {
        val store = InMemoryKeyValueStore()
        val now = System.currentTimeMillis()
        store.putString(
            "scout.session",
            """{"id":"old-session","startedAt":${now - 60_000},"lastActive":${now - 5_000},"sampled":true,""" +
                """"startIso":"2026-12-15T10:00:00Z","samplingSource":"fallback"}""",
        )
        store.putString("scout.breadcrumbs", """[{"type":"navigation","message":"Home","time":"2026-12-15T10:00:01Z"}]""")
        store.putString(
            "scout.active_root",
            """{"traceId":"t","spanId":"s","name":"screen_view","startNanos":1,"attrs":{"screen.name":"Home"}}""",
        )
        store.putString(
            "scout.pending_crash",
            """{"marker":"upgrade","error.type":"java.lang.IllegalStateException","error.message":"boom",""" +
                """"scout.crash_epoch_millis":"${now - 5_000}"}""",
        )

        val upgraded = launch(store)
        assertEquals("old-session", upgraded.sessionId, "the session format is read as before")
        upgraded.replayPendingCrash()
        upgraded.forceFlush()
        sink.awaitSpan("upgrade", ScoutSpans.NATIVE_CRASH)
        assertNull(upgraded.takeUncleanExit(), "no marker yet")
        assertFalse(upgraded.anrExitAlreadyReported(now - 10_000, pid = 4242), "no hangs yet")
        assertEquals("delivery", upgraded.sessionAttrsAt(now - 600_000)[ScoutAttributes.CRASH_SESSION_SOURCE])
    }
}
