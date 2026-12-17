package io.base14.scout.android.instrumentation

/**
 * The ANR watchdog's bookkeeping for one ping, in elapsedRealtime milliseconds. A main thread
 * that leaves the ping unanswered is judged by the watchdog's own polls (each adds a poll
 * interval), so a pause of the whole process (a debugger, the cached-apps freezer, deep sleep),
 * which stops this thread too, doesn't count as a hang. Such a pause shows as an oversleep: the
 * main thread then gets one poll to answer, and the pause is taken out of the hang's length.
 * Once per ping: under steady starvation every poll oversleeps, so after that one grace the
 * whole silence since the ping, less that pause, is judged.
 */
internal class WatchdogTimer(
    private val pollMs: Long,
    private val oversleepSlackMs: Long,
) {
    private var pingAt = 0L
    private var frozenMs = 0L
    private var graceTicks = 0
    private var graceGiven = false

    /** How long the main thread is judged to have left the ping unanswered. */
    var blockedMs = 0L
        private set

    fun pinged(now: Long) {
        pingAt = now
        frozenMs = 0L
        graceTicks = 0
        graceGiven = false
        blockedMs = 0L
    }

    /** A poll at [now] found the ping still unanswered. */
    fun unanswered(now: Long) {
        if (graceTicks > 0) {
            graceTicks--
            return
        }
        blockedMs += pollMs
        // After the grace, the whole silence since the ping, less the pause already taken out.
        if (graceGiven) blockedMs = maxOf(blockedMs, now - pingAt - frozenMs)
    }

    /** A poll's sleep overran by [oversleptMs]; [answered] if the ping was answered meanwhile. */
    fun slept(
        oversleptMs: Long,
        answered: Boolean,
    ) {
        if (oversleptMs <= oversleepSlackMs || graceGiven || answered) return
        graceGiven = true
        frozenMs += oversleptMs
        graceTicks = 1
    }

    /** The hang's length at [now] (or when the ping was answered), without the pause. */
    fun hungFor(now: Long): Long = now - pingAt - frozenMs
}
