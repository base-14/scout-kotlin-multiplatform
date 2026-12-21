package io.base14.scout.ios

/**
 * The hang watchdog's judgement, apart from its threads and clock so it can be tested: fed, after
 * each poll's sleep, when the sleep began, when it ended and when the main thread last answered
 * the heartbeat (all in milliseconds of one monotonic clock), it says when a hang starts, goes on
 * and ends. Not thread-safe: the watchdog's own thread calls it.
 *
 * A sleep that overruns by more than [stallSlackMs] means this thread didn't run either (the
 * process was suspended or stopped, or the CPU starved it), so the main thread may simply not
 * have had a turn: it gets one threshold's time to answer before it is judged. That grace is given
 * once per heartbeat. Under steady starvation every poll overruns, and a grace renewed on each one
 * would never let a main thread that stopped answering be judged.
 */
internal class HangDetector(
    private val thresholdMs: Long,
) {
    sealed interface Event {
        /** A hang began at [startMs] and has lasted [elapsedMs]; take the main thread's stack now. */
        data class Started(val startMs: Long, val elapsedMs: Long) : Event

        data class Continues(val elapsedMs: Long) : Event

        data class Ended(val durationMs: Long) : Event
    }

    val pollIntervalMs: Long = pollIntervalMs(thresholdMs)

    /** How much later than asked a sleep may end before this thread counts as stalled. */
    val stallSlackMs: Long = minOf(1_000L, thresholdMs - 2 * pollIntervalMs).coerceAtLeast(pollIntervalMs / 2)

    private var inHang = false
    private var hangStartMs = 0L

    /** The last grace: when this thread ran again after the stall, until when, for which heartbeat. */
    private var stalledAtMs = 0L
    private var graceUntilMs = 0L
    private var graceHeartbeatMs: Long? = null

    fun check(
        sleptFromMs: Long,
        nowMs: Long,
        heartbeatMs: Long,
    ): Event? {
        if (nowMs - sleptFromMs > pollIntervalMs * 2 + stallSlackMs && heartbeatMs != graceHeartbeatMs) {
            stalledAtMs = nowMs
            graceUntilMs = nowMs + thresholdMs
            graceHeartbeatMs = heartbeatMs
        }
        // Still waiting for the main thread's first answer since the stall. If it doesn't answer
        // within the grace period, its silence since the stall is judged: the time the process
        // was frozen is no hang. Only the first overrun per heartbeat sets the stall, so steady
        // starvation still adds up.
        if (nowMs < graceUntilMs && heartbeatMs < stalledAtMs) return null
        val elapsedMs = nowMs - maxOf(heartbeatMs, stalledAtMs)
        if (elapsedMs >= thresholdMs) {
            if (!inHang) {
                inHang = true
                // Not before the stall: the main thread may have had no turn during it.
                hangStartMs = maxOf(heartbeatMs, stalledAtMs)
                return Event.Started(hangStartMs, nowMs - hangStartMs)
            }
            return Event.Continues(nowMs - hangStartMs)
        }
        if (inHang) {
            inHang = false
            // The heartbeats queued during the hang ran as soon as it ended.
            return Event.Ended(heartbeatMs - hangStartMs)
        }
        return null
    }

    /**
     * Checking stopped at [pausedAtMs] (the app went to the background). The main thread ran the
     * notification that paused it, so a hang going on had ended by then.
     */
    fun paused(pausedAtMs: Long): Event? {
        graceUntilMs = 0
        graceHeartbeatMs = null
        if (!inHang) return null
        inHang = false
        return Event.Ended(pausedAtMs - hangStartMs)
    }

    companion object {
        /** How often the watchdog checks for a [thresholdMs] hang; also what reports of its hangs allow for. */
        fun pollIntervalMs(thresholdMs: Long): Long = maxOf(200L, thresholdMs / 5)
    }
}
