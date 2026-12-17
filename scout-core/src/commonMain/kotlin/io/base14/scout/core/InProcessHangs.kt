package io.base14.scout.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * Hangs the in-process watchdog reported, kept so the OS's later report of the same hang is not
 * counted again: Android exit info's `REASON_ANR` on the next launch, iOS MetricKit's
 * `MXHangDiagnostic` a launch or more later. Each hang absorbs one later report.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
object InProcessHangs {
    /**
     * A hang as the watchdog saw it: when the main thread stopped responding, for how long, and
     * in which process (Android), which is what ties it to the OS's exit record of the kill.
     */
    @Serializable
    data class Hang(
        @SerialName("t") val startMillis: Long,
        @SerialName("d") val durationMs: Long,
        @SerialName("p") val pid: Int? = null,
        /** When the main thread answered again; null while it hadn't. */
        @SerialName("r") val recoveredAtMillis: Long? = null,
    ) {
        val reportedAtMillis: Long get() = startMillis + durationMs
    }

    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_KEPT = 50

    /** Slack for clock and rounding differences between the watchdog and the OS. */
    private const val CLOCK_SLACK_MS = 5_000L

    /**
     * How long after the watchdog reported a hang the OS's ANR kill can still be that hang. The
     * watchdog fires at its threshold (5 s by default); the OS declares the ANR when its own
     * timeout runs out, which for a background service is 200 s, then dumps traces and kills.
     * A foreground ANR waits on the user's answer to the dialog. A wide window costs little: a
     * second hang would have been reported by the watchdog too, and the newest report is matched.
     */
    const val ANR_EXIT_WINDOW_MS = 240_000L

    /**
     * A hang that recovered can still be the one the OS kills for: the ANR dialog's "Close app"
     * can land just after the main thread got going again. Longer before the kill, it's another
     * hang, which the watchdog reports (and saves) itself.
     */
    private const val RECOVERED_BEFORE_KILL_MS = 10_000L

    /** Slack around a MetricKit payload window, as for crashes. */
    private const val WINDOW_SLACK_MS = 60_000L

    /** The watchdog's duration is sampled once per poll (at most 1 s), MetricKit's is measured. */
    private const val DURATION_SLACK_MS = 1_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(Hang.serializer())

    /**
     * Removes and returns true for the hang an exit record's ANR kill at [exitMillis] ends. With
     * the killed process's [pid], the newest hang that process reported before the kill that was
     * still going (or recovered only just before it): an ANR dialog can wait on the user for
     * minutes, so no time window holds. Without one (a hang
     * saved by an older version), the newest reported at most [ANR_EXIT_WINDOW_MS] before it.
     */
    fun absorbAnrExit(
        recent: MutableList<Hang>,
        exitMillis: Long,
        pid: Int? = null,
    ): Boolean {
        val best =
            recent.withIndex()
                .filter { (_, h) ->
                    if (pid != null && h.pid != null) {
                        h.pid == pid &&
                            h.reportedAtMillis <= exitMillis + CLOCK_SLACK_MS &&
                            (h.recoveredAtMillis == null || exitMillis - h.recoveredAtMillis <= RECOVERED_BEFORE_KILL_MS)
                    } else {
                        exitMillis - h.reportedAtMillis in -CLOCK_SLACK_MS..ANR_EXIT_WINDOW_MS
                    }
                }
                .maxByOrNull { (_, h) -> h.reportedAtMillis } ?: return false
        recent.removeAt(best.index)
        return true
    }

    /**
     * Removes and returns true for the hang this MetricKit hang report copies: it started inside
     * the payload window and lasted at least as long as the watchdog saw. MetricKit measures the
     * whole hang, the watchdog stops counting when it reports, so a shorter MetricKit hang is
     * another one.
     */
    fun absorbMetricKitHang(
        recent: MutableList<Hang>,
        windowBegin: Long,
        windowEnd: Long,
        durationMs: Long,
    ): Boolean {
        if (windowEnd < windowBegin) return false
        val best =
            recent.withIndex().firstOrNull { (_, h) ->
                h.startMillis >= windowBegin - WINDOW_SLACK_MS &&
                    h.startMillis <= windowEnd + WINDOW_SLACK_MS &&
                    durationMs + DURATION_SLACK_MS >= h.durationMs
            } ?: return false
        recent.removeAt(best.index)
        return true
    }

    fun decode(raw: String?): MutableList<Hang> =
        raw?.let { runCatching { json.decodeFromString(listSerializer, it) }.getOrNull() }?.toMutableList() ?: mutableListOf()

    /** The list to persist: entries from the last week, newest [MAX_KEPT]. */
    fun encode(
        recent: List<Hang>,
        nowMillis: Long,
    ): String {
        val cutoff = nowMillis - KEEP_MS
        val kept = recent.filter { it.startMillis >= cutoff }.sortedBy { it.startMillis }.takeLast(MAX_KEPT)
        return json.encodeToString(listSerializer, kept)
    }
}
