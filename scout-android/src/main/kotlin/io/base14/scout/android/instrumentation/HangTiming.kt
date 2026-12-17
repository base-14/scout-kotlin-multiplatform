package io.base14.scout.android.instrumentation

/**
 * Times the hang the ANR watchdog reported: from the ping the main thread left unanswered to the
 * moment it ran it. The report itself goes out when the hang crosses the threshold (the process
 * may be killed any moment after), so its anr.duration is the time to detection; this gives the
 * whole length once the hang is over. Clock readings are uptime milliseconds.
 */
internal class HangTiming {
    class Ended(val anrId: String, val startUptimeMs: Long, val endUptimeMs: Long) {
        val durationMs: Long get() = endUptimeMs - startUptimeMs
    }

    private var pingAt = 0L
    private var reportedId: String? = null
    private var reportedPingAt = 0L

    /** A ping was posted to the main thread at [uptimeMs]. */
    fun pinged(uptimeMs: Long) {
        pingAt = uptimeMs
    }

    /** The hang of the current ping was reported under [anrId]. */
    fun reported(anrId: String) {
        reportedId = anrId
        reportedPingAt = pingAt
    }

    /** The main thread ran the ping at [answeredUptimeMs]; the reported hang that ended, once. */
    fun answered(answeredUptimeMs: Long): Ended? {
        val id = reportedId ?: return null
        reportedId = null
        if (answeredUptimeMs < reportedPingAt) return null
        return Ended(id, reportedPingAt, answeredUptimeMs)
    }
}
