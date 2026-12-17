package io.base14.scout.core

import io.base14.scout.core.InProcessHangs.Hang
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InProcessHangsTest {
    private val t0 = 1_800_000_000_000L

    @Test
    fun anrKillAfterTheWatchdogReportIsThatHang() {
        val recent = mutableListOf(Hang(t0, 5_000))
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 - 60_000), "a kill before the hang is another")
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 + 5_000 + InProcessHangs.ANR_EXIT_WINDOW_MS + 1), "too late")
        assertTrue(InProcessHangs.absorbAnrExit(recent, t0 + 12_000))
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 + 12_000), "one hang absorbs one kill")
    }

    @Test
    fun anrKillOfTheSameProcessMatchesHowEverLongTheDialogWaited() {
        val recent = mutableListOf(Hang(t0, 5_000, pid = 4242))
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 + 480_000, pid = 777), "another process's kill")
        assertTrue(InProcessHangs.absorbAnrExit(recent, t0 + 480_000, pid = 4242), "the dialog waited 8 minutes")
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 + 480_000, pid = 4242), "one hang absorbs one kill")
    }

    @Test
    fun aHangThatRecoveredIsNotALaterKillOfTheSameProcess() {
        val recovered = Hang(t0, 5_000, pid = 4242, recoveredAtMillis = t0 + 6_000)
        assertFalse(InProcessHangs.absorbAnrExit(mutableListOf(recovered), t0 + 120_000, pid = 4242), "a later hang the OS killed")
        // The ANR dialog's "Close app" just after the main thread got going again.
        assertTrue(InProcessHangs.absorbAnrExit(mutableListOf(recovered), t0 + 9_000, pid = 4242))
    }

    @Test
    fun aHangReportedAfterTheKillIsNotIt() {
        val recent = mutableListOf(Hang(t0, 5_000, pid = 4242))
        assertFalse(InProcessHangs.absorbAnrExit(recent, t0 - 60_000, pid = 4242))
    }

    @Test
    fun theNewestReportedHangIsTheOneTheKillEnds() {
        val older = Hang(t0, 5_000)
        val newer = Hang(t0 + 30_000, 5_000)
        val recent = mutableListOf(older, newer)
        assertTrue(InProcessHangs.absorbAnrExit(recent, t0 + 50_000))
        assertEquals(listOf(older), recent)
    }

    @Test
    fun metricKitHangMatchesAHangInItsWindowThatLastedAsLong() {
        val recent = mutableListOf(Hang(t0, 5_200))
        assertFalse(InProcessHangs.absorbMetricKitHang(recent, t0 + 3_600_000, t0 + 3_900_000, 8_000), "outside the window")
        assertFalse(InProcessHangs.absorbMetricKitHang(recent, t0, t0 + 60_000, 2_000), "a shorter hang is another")
        assertTrue(InProcessHangs.absorbMetricKitHang(recent, t0 - 30_000, t0 + 30_000, 9_500))
        assertFalse(InProcessHangs.absorbMetricKitHang(recent, t0 - 30_000, t0 + 30_000, 9_500), "one hang absorbs one report")
    }

    @Test
    fun keepsAWeekAtMost() {
        val now = t0 + 8L * 24 * 60 * 60 * 1000
        val kept = InProcessHangs.decode(InProcessHangs.encode(listOf(Hang(t0, 5_000), Hang(now - 1_000, 6_000)), now))
        assertEquals(listOf(Hang(now - 1_000, 6_000)), kept)
    }
}
