package io.base14.scout.android.instrumentation

import io.base14.scout.core.platform.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HangLedgerTest {
    private val store = InMemoryKeyValueStore()
    private val seenStore = InMemoryKeyValueStore()

    private class Sink : HangLedger.Sink {
        var disabledSince: Long? = null
        val crashes = ArrayList<Long>()
        val deaths = ArrayList<Long>()
        val emitted = ArrayList<Pair<UnfinishedHang, Boolean>>()
        var deliver = true

        override fun occurredWhileDisabled(epochMillis: Long) = disabledSince?.let { epochMillis >= it } ?: false

        override fun crashReportedBetween(
            fromMillis: Long,
            toMillis: Long,
        ) = crashes.any { it in fromMillis..toMillis }

        override fun noteDeathReported(epochMillis: Long) {
            deaths.add(epochMillis)
        }

        override fun emit(
            hang: UnfinishedHang,
            live: Boolean,
        ) {
            emitted.add(hang to live)
        }

        override fun flushLive(
            hang: UnfinishedHang,
            onDelivered: () -> Unit,
        ) {
            if (deliver) onDelivered()
        }

        override fun replay(
            hang: UnfinishedHang,
            delete: () -> Unit,
        ) {
            emit(hang, live = false)
            if (deliver) delete()
        }
    }

    private fun ledger(
        sink: Sink,
        persist: Boolean = true,
    ) = HangLedger(store, seenStore, persist, sink)

    private fun hang(
        start: Long = 10_000,
        pid: Int = 100,
    ) = UnfinishedHang(start, start + 5_000, 5_000, "stack", "[]", "Home", pid)

    @Test
    fun aHangTheProcessDiedInIsReportedOnceOnTheNextLaunch() {
        val first = ledger(Sink())
        first.takeUnfinished()
        first.started(hang())
        first.continues(hang(), 10_000 + 12_000)

        val sink = Sink()
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(1, next.replay())
        val (sent, live) = sink.emitted.single()
        assertFalse(live)
        assertFalse(sent.recovered)
        assertEquals(12_000, sent.durationMs, "up to when it was last seen")
        assertEquals(listOf(22_000L), sink.deaths, "it explains the death: no unclean exit")

        val third = ledger(Sink())
        third.takeUnfinished()
        assertEquals(0, third.replay(), "reported once")
    }

    @Test
    fun lastSeenWritesAreThrottled() {
        val l = ledger(Sink())
        l.started(hang())
        l.continues(hang(), 16_000)
        assertNull(seenStore.getString(HangLedger.KEY_SEEN), "within 5 s of the last write")
        l.continues(hang(), 20_001)
        assertEquals("10000:20001", seenStore.getString(HangLedger.KEY_SEEN))
    }

    @Test
    fun anEndedHangIsReportedLiveAndForgottenOnceDelivered() {
        val sink = Sink()
        val l = ledger(sink)
        l.started(hang())
        l.ended(hang().copy(lastSeenMillis = 18_000))
        val (sent, live) = sink.emitted.single()
        assertTrue(live)
        assertTrue(sent.recovered)
        assertEquals(8_000, sent.durationMs)
        assertNull(store.getString(HangLedger.KEY_HANG))
        assertNull(store.getString(HangLedger.KEY_RECOVERED))

        val next = ledger(Sink())
        next.takeUnfinished()
        assertEquals(0, next.replay())
    }

    @Test
    fun anEndedHangNotYetDeliveredIsReportedOnTheNextLaunchAsRecovered() {
        val sink = Sink().apply { deliver = false }
        val l = ledger(sink)
        l.started(hang())
        l.ended(hang().copy(lastSeenMillis = 18_000))

        val nextSink = Sink()
        val next = ledger(nextSink)
        next.takeUnfinished()
        assertEquals(1, next.replay())
        val (sent, live) = nextSink.emitted.single()
        assertFalse(live)
        assertTrue(sent.recovered)
        assertEquals(8_000, sent.durationMs)
        assertTrue(nextSink.deaths.isEmpty(), "it ended: it didn't kill the process")
        assertTrue(next.replayedHangCovers(100, 18_000 + 10_000), "an ANR kill right after it is the same hang")
        assertFalse(next.replayedHangCovers(100, 18_000 + 10_001), "a kill later is another hang")
    }

    @Test
    fun aHangTheProcessCrashedInIsLeftToTheCrashReport() {
        ledger(Sink()).started(hang())
        val sink = Sink().apply { crashes.add(16_500) }
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(0, next.replay())
        assertTrue(sink.emitted.isEmpty())
        assertTrue(sink.deaths.isEmpty())
    }

    @Test
    fun aReplayedHangCoversItsProcesssAnrExitOnly() {
        ledger(Sink()).started(hang(pid = 4242))
        val next = ledger(Sink())
        next.takeUnfinished()
        next.replay()
        assertTrue(next.replayedHangCovers(4242, 16_000))
        assertFalse(next.replayedHangCovers(4243, 16_000), "another process")
        assertFalse(next.replayedHangCovers(4242, 9_000), "an exit before the hang began")
    }

    @Test
    fun aLaunchThatStartsDisabledKeepsTheHangForALaterOne() {
        ledger(Sink()).started(hang())
        // Taken at install, but this launch never reaches an enabled point: replay never runs.
        ledger(Sink()).takeUnfinished()

        val sink = Sink()
        val later = ledger(sink)
        later.takeUnfinished()
        assertEquals(1, later.replay())
        assertEquals(1, sink.emitted.size)
    }

    @Test
    fun aHangFromWhileRumWasDisabledIsNeverReported() {
        ledger(Sink()).started(hang())
        val sink = Sink().apply { disabledSince = 5_000 }
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(0, next.replay())
        assertTrue(sink.emitted.isEmpty())
    }

    @Test
    fun aSecondaryProcessNeitherSavesNorReplaysHangs() {
        ledger(Sink()).started(hang())
        val sink = Sink()
        val remote = ledger(sink, persist = false)
        remote.takeUnfinished()
        remote.started(hang(start = 50_000, pid = 7))
        assertEquals(0, remote.replay())
        assertEquals(hang(), UnfinishedHang.decode(store.getString(HangLedger.KEY_HANG)), "the main process's hang is untouched")

        remote.ended(hang(start = 50_000, pid = 7))
        assertTrue(sink.emitted.single().second, "still reported when it ends")
        assertEquals(hang(), UnfinishedHang.decode(store.getString(HangLedger.KEY_HANG)))
    }

    @Test
    fun aHangDiscardedWhileDisabledIsForgotten() {
        val l = ledger(Sink())
        l.started(hang())
        l.discard()
        val sink = Sink()
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(0, next.replay())
    }

    @Test
    fun clearForgetsEveryHangLeftOnDisk() {
        // One ended but undelivered, one taken but not replayed, one the process died in.
        ledger(Sink().apply { deliver = false }).ended(hang(start = 1_000))
        ledger(Sink()).takeUnfinished()
        val l = ledger(Sink())
        l.started(hang())
        l.continues(hang(), 10_000 + 12_000)

        HangLedger.clear(store, seenStore)

        assertNull(store.getString(HangLedger.KEY_HANG))
        assertNull(store.getString(HangLedger.KEY_RECOVERED))
        assertNull(store.getString(HangLedger.KEY_UNFINISHED))
        assertNull(seenStore.getString(HangLedger.KEY_SEEN))
        val sink = Sink()
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(0, next.replay())
        assertTrue(sink.emitted.isEmpty())
    }

    @Test
    fun clearRemovesTheLedgerKeysDurably() {
        val durable = ArrayList<String>()
        val recording =
            object : io.base14.scout.core.platform.KeyValueStore by store {
                override fun removeDurable(key: String) {
                    durable.add(key)
                    store.removeDurable(key)
                }
            }

        HangLedger.clear(recording, seenStore)

        assertEquals(
            setOf(HangLedger.KEY_HANG, HangLedger.KEY_RECOVERED, HangLedger.KEY_UNFINISHED),
            durable.toSet(),
        )
    }

    @Test
    fun aReplayedHangStaysSavedUntilItsReportIsOut() {
        val first = ledger(Sink())
        first.takeUnfinished()
        first.started(hang())

        // This launch sends it, then dies before the export.
        val dying = ledger(Sink().apply { deliver = false })
        dying.takeUnfinished()
        assertEquals(1, dying.replay())

        val sink = Sink()
        val next = ledger(sink)
        next.takeUnfinished()
        assertEquals(1, next.replay(), "sent again by the next launch")
        assertEquals(10_000, sink.emitted.single().first.startMillis)

        val third = ledger(Sink())
        third.takeUnfinished()
        assertEquals(0, third.replay(), "forgotten once out")
    }

    @Test
    fun onlyTheDeliveredHangIsForgotten() {
        val first = ledger(Sink())
        first.takeUnfinished()
        first.started(hang(start = 10_000, pid = 100))
        val second = ledger(Sink())
        second.takeUnfinished()
        second.started(hang(start = 50_000, pid = 200))

        // One of the two is delivered.
        var calls = 0
        val sink =
            object : HangLedger.Sink by Sink() {
                override fun replay(
                    hang: UnfinishedHang,
                    delete: () -> Unit,
                ) {
                    if (calls++ == 0) delete()
                }
            }
        val third = HangLedger(store, seenStore, true, sink)
        third.takeUnfinished()
        assertEquals(2, third.replay())

        val last = Sink()
        val fourth = ledger(last)
        fourth.takeUnfinished()
        assertEquals(1, fourth.replay())
        assertEquals(50_000, last.emitted.single().first.startMillis)
    }
}
