package io.base14.scout.android.instrumentation

import io.base14.scout.core.platform.KeyValueStore

/**
 * Keeps the ANR watchdog's hangs on disk until their reports are out, and reports on a later
 * launch those an earlier process didn't get out: a hang it died in, or one that ended but whose
 * report wasn't delivered. Only the main process keeps hangs ([persist]): the preferences files
 * are shared by all of an app's processes, and a `:remote` process must not take or replay the
 * main process's hang. Other processes report their hangs when they end, and keep nothing.
 */
internal class HangLedger(
    private val store: KeyValueStore,
    /** Its own small file: the last-seen time is rewritten while a hang lasts. */
    private val seenStore: KeyValueStore,
    private val persist: Boolean,
    private val sink: Sink,
) {
    interface Sink {
        fun occurredWhileDisabled(epochMillis: Long): Boolean

        /** A crash report of the process that died in this hang was already sent this launch. */
        fun crashReportedBetween(
            fromMillis: Long,
            toMillis: Long,
        ): Boolean

        fun noteDeathReported(epochMillis: Long)

        /** Sends the hang's `anr` span; [live] when this process saw it end. */
        fun emit(
            hang: UnfinishedHang,
            live: Boolean,
        )

        /** Exports a live hang's span now; [onDelivered] once it is out. */
        fun flushLive(
            hang: UnfinishedHang,
            onDelivered: () -> Unit,
        )

        /**
         * Sends a hang an earlier process left, as [emit] with live = false; [delete] once its
         * span is exported (ScoutCore.replaySaved), at once if nothing was sent.
         */
        fun replay(
            hang: UnfinishedHang,
            delete: () -> Unit,
        )
    }

    private val lock = Any()
    private var toReplay: List<UnfinishedHang> = emptyList()
    private val replayed = ArrayList<UnfinishedHang>()
    private var lastSeenWrite = 0L

    /**
     * Moves what earlier processes left to the hangs still to report, before this process's
     * watchdog saves its own under the same keys. Kept on disk until [replay] reports them, so
     * a launch that starts disabled leaves them for a later one.
     */
    fun takeUnfinished() {
        if (!persist) return
        synchronized(lock) {
            val earlier = UnfinishedHang.decodeList(store.getString(KEY_UNFINISHED))
            val recovered = UnfinishedHang.decodeList(store.getString(KEY_RECOVERED))
            val last =
                UnfinishedHang.decode(store.getString(KEY_HANG))
                    ?.let { UnfinishedHang.withSeen(it, seenStore.getString(KEY_SEEN)) }
            val all = (earlier + recovered + listOfNotNull(last)).distinctBy { it.pid to it.startMillis }
            if (all.isNotEmpty()) store.putStringDurable(KEY_UNFINISHED, UnfinishedHang.encodeList(all))
            seenStore.remove(KEY_SEEN)
            store.remove(KEY_RECOVERED)
            store.removeDurable(KEY_HANG)
            toReplay = all
        }
    }

    /** The watchdog noticed [hang]: saved until it ends. */
    fun started(hang: UnfinishedHang) {
        if (!persist) return
        synchronized(lock) {
            store.putStringDurable(KEY_HANG, hang.toJson().toString())
            lastSeenWrite = hang.lastSeenMillis
        }
    }

    /** Still hung at [seenMillis]; written at most every [SEEN_WRITE_INTERVAL_MS]. */
    fun continues(
        hang: UnfinishedHang,
        seenMillis: Long,
    ) {
        if (!persist) return
        synchronized(lock) {
            if (seenMillis - lastSeenWrite < SEEN_WRITE_INTERVAL_MS) return
            lastSeenWrite = seenMillis
            seenStore.putString(KEY_SEEN, UnfinishedHang.seenValue(hang.startMillis, seenMillis))
        }
    }

    /**
     * The main thread answered: [hang] carries its whole length. Reported now; kept on disk,
     * marked recovered, until its span is delivered. A span the periodic export sent just
     * before the flush reads as undelivered (see ScoutCore.flushAfterInProcessAnr), so if the
     * process then dies before another report clears it, it is sent again: rare, and a
     * duplicate beats a loss.
     */
    fun ended(hang: UnfinishedHang) {
        val done = hang.copy(recovered = true)
        if (persist) {
            synchronized(lock) {
                val kept = UnfinishedHang.decodeList(store.getString(KEY_RECOVERED)) + done
                store.putStringDurable(KEY_RECOVERED, UnfinishedHang.encodeList(kept))
                seenStore.remove(KEY_SEEN)
                store.removeDurable(KEY_HANG)
            }
        }
        sink.emit(done, live = true)
        sink.flushLive(done) { if (persist) delivered(done) }
    }

    /** The hang ended while RUM was disabled: forgotten, never reported. */
    fun discard() {
        if (!persist) return
        synchronized(lock) {
            seenStore.remove(KEY_SEEN)
            store.removeDurable(KEY_HANG)
        }
    }

    private fun delivered(hang: UnfinishedHang) {
        synchronized(lock) {
            val kept = UnfinishedHang.decodeList(store.getString(KEY_RECOVERED))
            val rest = kept.filterNot { it.pid == hang.pid && it.startMillis == hang.startMillis }
            if (rest.isEmpty()) store.removeDurable(KEY_RECOVERED) else store.putStringDurable(KEY_RECOVERED, UnfinishedHang.encodeList(rest))
        }
    }

    /**
     * Reports what [takeUnfinished] found, each in the session it happened in. Run after the
     * crash replays (a crash during a hang is that process's death, reported once, as the crash)
     * and before exit info (which skips the OS's ANR record of a hang reported here). Each hang
     * stays on disk until its span is exported, so a launch that dies first leaves it to the next,
     * which sends it again under the same anr.report_id. The number of reports sent.
     */
    fun replay(): Int {
        if (!persist) return 0
        val hangs = synchronized(lock) { toReplay.also { toReplay = emptyList() } }
        var sent = 0
        for (hang in hangs) {
            if (sink.occurredWhileDisabled(hang.startMillis)) {
                forget(hang)
                continue
            }
            if (!hang.recovered) {
                // Last seen up to one write interval (and a poll) before the process died.
                if (sink.crashReportedBetween(hang.startMillis, hang.lastSeenMillis + SEEN_WRITE_INTERVAL_MS + DEATH_SLACK_MS)) {
                    forget(hang)
                    continue
                }
                // The hang explains its process's death: no app_unclean_exit for it.
                sink.noteDeathReported(hang.lastSeenMillis)
            }
            synchronized(lock) { replayed.add(hang) }
            sink.replay(hang) { forget(hang) }
            sent++
        }
        return sent
    }

    /** [hang] was reported (or never will be): no later launch replays it. */
    private fun forget(hang: UnfinishedHang) {
        synchronized(lock) {
            val kept = UnfinishedHang.decodeList(store.getString(KEY_UNFINISHED))
            val rest = kept.filterNot { it.pid == hang.pid && it.startMillis == hang.startMillis }
            if (rest.size == kept.size) return
            if (rest.isEmpty()) store.removeDurable(KEY_UNFINISHED) else store.putStringDurable(KEY_UNFINISHED, UnfinishedHang.encodeList(rest))
        }
    }

    /**
     * True when a hang replayed this launch is the one the OS killed [pid] for at [exitMillis]:
     * one the process died in, or one that ended shortly before the kill (the OS's ANR dialog
     * outlives the hang; [RECOVERED_BEFORE_KILL_MS]).
     */
    fun replayedHangCovers(
        pid: Int,
        exitMillis: Long,
    ): Boolean =
        synchronized(lock) {
            replayed.any {
                it.pid == pid && exitMillis >= it.startMillis &&
                    (!it.recovered || exitMillis - it.lastSeenMillis <= RECOVERED_BEFORE_KILL_MS)
            }
        }

    companion object {
        const val KEY_HANG = "scout.anr.hang"
        const val KEY_SEEN = "scout.anr.hang_seen"
        const val KEY_RECOVERED = "scout.anr.recovered_hangs"
        const val KEY_UNFINISHED = "scout.anr.unfinished_hangs"
        const val SEEN_WRITE_INTERVAL_MS = 5_000L

        /** An ANR kill this soon after a hang ended is that hang's. */
        const val RECOVERED_BEFORE_KILL_MS = 10_000L
        private const val DEATH_SLACK_MS = 2_000L

        /** Forgets every hang left on disk, e.g. when ANR tracking is off and nothing will replay them. */
        fun clear(
            store: KeyValueStore,
            seenStore: KeyValueStore,
        ) {
            seenStore.remove(KEY_SEEN)
            store.removeDurable(KEY_RECOVERED)
            store.removeDurable(KEY_UNFINISHED)
            store.removeDurable(KEY_HANG)
        }
    }
}
