package io.base14.scout.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PendingHangTest {
    @Test
    fun roundTrips() {
        val hang = PendingHang(1_000, 9_018, "0x1 main + 4\n0x2", """[{"name":"/App"}]""", "Home")
        val decoded = PendingHang.decode(hang.encode())
        assertEquals(hang, decoded)
        assertEquals(8_018, decoded!!.durationMs)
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
}
