package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnfinishedHangTest {
    private val hang =
        UnfinishedHang(
            startMillis = 1_000,
            lastSeenMillis = 6_200,
            detectionMs = 5_200,
            mainStack = "java.lang.Thread.sleep(Native Method)",
            threadsJson = "[{\"name\":\"main\"}]",
            screenName = "MainActivity",
            pid = 4410,
        )

    @Test
    fun aSavedHangReadsBackTheSame() {
        assertEquals(hang, UnfinishedHang.decode(hang.toJson().toString()))
        assertEquals(5_200, hang.durationMs)
    }

    @Test
    fun theLastSeenTimeExtendsTheHang() {
        val seen = UnfinishedHang.withSeen(hang, UnfinishedHang.seenValue(1_000, 9_000))
        assertEquals(8_000, seen.durationMs)
    }

    @Test
    fun aSeenTimeOfAnotherHangOrAnEarlierOneIsIgnored() {
        assertEquals(hang, UnfinishedHang.withSeen(hang, UnfinishedHang.seenValue(2_000, 9_000)))
        assertEquals(hang, UnfinishedHang.withSeen(hang, UnfinishedHang.seenValue(1_000, 3_000)))
        assertEquals(hang, UnfinishedHang.withSeen(hang, "garbage"))
        assertEquals(hang, UnfinishedHang.withSeen(hang, null))
    }

    @Test
    fun theListKeepsTheNewestFive() {
        val hangs = (1..7).map { hang.copy(startMillis = it.toLong(), lastSeenMillis = it + 10L) }
        val kept = UnfinishedHang.decodeList(UnfinishedHang.encodeList(hangs))
        assertEquals((3..7).map { it.toLong() }, kept.map { it.startMillis })
    }

    @Test
    fun brokenOrImpossibleRecordsAreDropped() {
        assertNull(UnfinishedHang.decode("not json"))
        assertNull(UnfinishedHang.decode("{\"start\":5,\"seen\":1}"))
        assertTrue(UnfinishedHang.decodeList("[1, {\"start\":1}]").isEmpty())
    }
}
