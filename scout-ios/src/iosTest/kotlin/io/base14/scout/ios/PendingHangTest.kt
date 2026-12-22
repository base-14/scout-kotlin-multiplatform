package io.base14.scout.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PendingHangTest {
    @Test
    fun roundTrips() {
        val hang = PendingHang(1_000, 9_018, "0x1 main + 4\n0x2", """[{"name":"/App"}]""", "Home", 4242, 5_120)
        val decoded = PendingHang.decode(hang.encode())
        assertEquals(hang, decoded)
        assertEquals(8_018, decoded!!.durationMs)
    }

    @Test
    fun anEndedHangKeepsItsRecoveredMark() {
        val hang = PendingHang(1_000, 9_018, "", null, "Home", 4242, 5_120, recovered = true)
        assertEquals(hang, PendingHang.decode(hang.encode()))
        // Saved before the mark existed: not recovered.
        assertEquals(false, PendingHang.decode("""{"start": 1000, "seen": 6000}""")!!.recovered)
    }

    @Test
    fun optionalFieldsMayBeMissing() {
        val hang = PendingHang(1_000, 6_000, "", null, null)
        assertEquals(hang, PendingHang.decode(hang.encode()))
    }

    @Test
    fun unreadableRecordsAreDropped() {
        assertNull(PendingHang.decode(null))
        assertNull(PendingHang.decode("not json"))
        assertNull(PendingHang.decode("""{"seen": 5}"""))
        assertNull(PendingHang.decode("""{"start": 9, "seen": 5}"""))
    }

    @Test
    fun lastSeenComesFromItsOwnKeyOnlyForTheSameHang() {
        val hang = PendingHang(1_000, 6_000, "", null, null)
        assertEquals(14_000, hang.withSeen("1000:14000").lastSeenMillis)
        // Another hang's value, an older one, or garbage leave it as saved.
        assertEquals(6_000, hang.withSeen("2000:14000").lastSeenMillis)
        assertEquals(6_000, hang.withSeen("1000:5000").lastSeenMillis)
        assertEquals(6_000, hang.withSeen("x").lastSeenMillis)
        assertEquals(6_000, hang.withSeen(null).lastSeenMillis)
    }

    @Test
    fun unfinishedHangsAreKeptAsAList() {
        val hangs = (1..7).map { PendingHang(it * 1_000L, it * 1_000L + 6_000, "s$it", null, null, it) }
        val kept = PendingHang.decodeList(PendingHang.encodeList(hangs))
        // The newest five.
        assertEquals(hangs.takeLast(5), kept)
        assertEquals(emptyList(), PendingHang.decodeList(null))
        assertEquals(emptyList(), PendingHang.decodeList("{}"))
    }
}
