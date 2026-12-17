package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HangTimingTest {
    @Test
    fun aReportedHangEndsWhenTheMainThreadRunsThePing() {
        val t = HangTiming()
        t.pinged(1_000)
        t.reported("a")
        val ended = t.answered(9_250)!!
        assertEquals("a", ended.anrId)
        assertEquals(1_000, ended.startUptimeMs)
        assertEquals(8_250, ended.durationMs)
    }

    @Test
    fun theEndIsReportedOnce() {
        val t = HangTiming()
        t.pinged(0)
        t.reported("a")
        t.answered(6_000)
        assertNull(t.answered(7_000))
    }

    @Test
    fun anAnsweredPingWithoutAReportEndsNothing() {
        val t = HangTiming()
        t.pinged(0)
        assertNull(t.answered(300))
    }

    @Test
    fun aLaterPingDoesNotMoveTheReportedHangsStart() {
        val t = HangTiming()
        t.pinged(100)
        t.reported("a")
        t.pinged(50_000)
        assertEquals(100, t.answered(6_100)!!.startUptimeMs)
    }
}
