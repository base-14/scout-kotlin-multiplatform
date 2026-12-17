package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WatchdogTimerTest {
    private val poll = 1_000L
    private val threshold = 5_000L

    /** Polls until the main thread is judged hung; the time then, or null within [until]. */
    private fun WatchdogTimer.run(
        from: Long,
        until: Long,
        sleepOf: (Long) -> Long,
    ): Long? {
        var now = from
        while (now < until) {
            unanswered(now)
            if (blockedMs >= threshold) return now
            val slept = sleepOf(now)
            now += slept
            slept(slept - poll, answered = false)
        }
        return null
    }

    @Test
    fun aHangIsJudgedAfterTheThresholdOfPolls() {
        val t = WatchdogTimer(poll, 1_000).apply { pinged(0) }
        assertEquals(4_000L, t.run(0, 60_000) { poll })
    }

    @Test
    fun aPauseOfTheWholeProcessGetsOneGraceAndIsTakenOutOfTheLength() {
        val t = WatchdogTimer(poll, 1_000).apply { pinged(0) }
        // The second poll's sleep lasts 30 s: the process was frozen.
        var first = true
        val judgedAt = t.run(0, 120_000) { if (first && it >= 1_000) 30_000L.also { first = false } else poll }!!
        assertTrue(judgedAt > 30_000, "not judged on waking")
        assertTrue(t.hungFor(judgedAt) < 10_000, "the 29 s pause is not the main thread's")
    }

    @Test
    fun steadyStarvationIsJudgedByTheFullSilenceAfterOneGrace() {
        // Every sleep takes 3 s: one grace, then the time since the ping is judged.
        val t = WatchdogTimer(poll, 1_000).apply { pinged(0) }
        val judgedAt = t.run(0, 60_000) { 3_000L }
        assertEquals(6_000L, judgedAt, "re-granting grace on every oversleep would never judge it")
    }

    @Test
    fun aNewPingGetsItsOwnGrace() {
        val t = WatchdogTimer(poll, 1_000).apply { pinged(0) }
        t.slept(5_000, answered = false)
        t.pinged(10_000)
        t.slept(5_000, answered = false)
        t.unanswered(16_000)
        assertEquals(0L, t.blockedMs, "graced")
    }
}
