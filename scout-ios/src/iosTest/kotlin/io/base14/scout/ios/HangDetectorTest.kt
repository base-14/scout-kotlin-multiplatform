package io.base14.scout.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HangDetectorTest {
    // Threshold 5 s: polls every 1 s; a sleep counts as stalled past 2 × 1 s + 1 s.
    private val detector = HangDetector(thresholdMs = 5_000)

    /** Runs polls of [sleepMs] each from [fromMs] until [untilMs], the main thread silent since [heartbeatMs]. */
    private fun silentPolls(fromMs: Long, untilMs: Long, sleepMs: Long, heartbeatMs: Long): List<HangDetector.Event> {
        val events = mutableListOf<HangDetector.Event>()
        var t = fromMs
        while (t + sleepMs <= untilMs) {
            detector.check(t, t + sleepMs, heartbeatMs)?.let(events::add)
            t += sleepMs
        }
        return events
    }

    @Test
    fun aMainThreadThatStopsAnsweringIsAHang() {
        val events = silentPolls(fromMs = 0, untilMs = 8_000, sleepMs = 1_000, heartbeatMs = 0)
        val started = assertIs<HangDetector.Event.Started>(events.first())
        assertEquals(0, started.startMs)
        assertEquals(5_000, started.elapsedMs)
        assertIs<HangDetector.Event.Ended>(detector.check(8_000, 9_000, 8_900))
    }

    @Test
    fun steadyStarvationStillFindsAHang() {
        // Every sleep overruns (4 s for 1 s asked) and the main thread never answers: the grace
        // is given once, for this heartbeat, then the whole silence is judged.
        val events = silentPolls(fromMs = 0, untilMs = 40_000, sleepMs = 4_000, heartbeatMs = 0)
        val started = assertIs<HangDetector.Event.Started>(events.firstOrNull(), "no hang found under starvation")
        // Judged once the grace (one threshold after the first stall at 4 s) ran out.
        assertEquals(4_000, started.startMs)
        assertTrue(started.elapsedMs >= 5_000)
    }

    @Test
    fun aStallTheMainThreadRecoversFromIsNoHang() {
        // Suspended for 30 s: this thread and the main thread both stopped. The main thread
        // answers right after.
        assertNull(detector.check(0, 30_000, 0))
        assertNull(detector.check(30_000, 31_000, 30_100))
        assertNull(detector.check(31_000, 32_000, 31_100))
    }

    @Test
    fun aMainThreadStillSilentAfterTheGraceIsJudged() {
        assertNull(detector.check(0, 30_000, 0))
        assertNull(silentPolls(fromMs = 30_000, untilMs = 34_000, sleepMs = 1_000, heartbeatMs = 0).firstOrNull())
        val started = assertIs<HangDetector.Event.Started>(detector.check(34_000, 35_000, 0))
        // From the stall, not from before it.
        assertEquals(30_000, started.startMs)
        assertEquals(5_000, started.elapsedMs)
    }

    @Test
    fun timeFrozenIsNotCountedAsSilence() {
        // Main busy for 2 s, then the process frozen for 30 s (debugger, foreground stall), then
        // main needs 2 s more and answers within two polls of waking: no hang.
        assertNull(detector.check(0, 1_000, 0))
        assertNull(detector.check(1_000, 2_000, 0))
        assertNull(detector.check(2_000, 32_000, 0))
        assertNull(detector.check(32_000, 33_000, 0))
        assertNull(detector.check(33_000, 34_000, 33_900))
        assertNull(detector.check(34_000, 35_000, 34_100))
    }

    @Test
    fun aStallGetsAGraceAgainOnceTheMainThreadAnswered() {
        assertNull(detector.check(0, 30_000, 0))
        assertNull(detector.check(30_000, 31_000, 30_100))
        // A second stall, after a new heartbeat: graced again.
        assertNull(detector.check(31_000, 60_000, 30_100))
        assertNull(detector.check(60_000, 61_000, 60_100))
    }

    @Test
    fun pauseEndsAHangAtThePause() {
        silentPolls(fromMs = 0, untilMs = 6_000, sleepMs = 1_000, heartbeatMs = 0)
        val ended = assertIs<HangDetector.Event.Ended>(detector.paused(7_500))
        assertEquals(7_500, ended.durationMs)
        assertNull(detector.paused(8_000))
    }

    @Test
    fun thePollIntervalHelperMatchesTheDetectors() {
        for (threshold in listOf(250L, 1_000L, 2_000L, 5_000L, 10_000L)) {
            assertEquals(HangDetector(threshold).pollIntervalMs, HangDetector.pollIntervalMs(threshold), "threshold $threshold")
        }
        assertEquals(200, HangDetector.pollIntervalMs(250))
        assertEquals(1_000, HangDetector.pollIntervalMs(5_000))
    }
}
