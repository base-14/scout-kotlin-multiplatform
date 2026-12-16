package io.base14.scout.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * iOS MetricKit crash reports arrive a launch or more after the crash and carry only the time
 * window of their payload. These helpers name a report by its cause and decide which reports are
 * copies of crashes KSCrash already caught in-process. Port of scout-react's `metrickit.ts`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
object MetricKitCrashes {
    /** An in-process crash not yet matched to a MetricKit report: time, build version, signal. */
    @Serializable
    data class InProcessCrash(
        @SerialName("t") val epochMillis: Long,
        @SerialName("v") val version: String? = null,
        @SerialName("s") val signal: Int? = null,
    )

    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_KEPT = 50

    /** Slack around the payload window, for clock and rounding differences. */
    private const val WINDOW_SLACK_MS = 60_000L

    const val ABORT_SIGNAL = 6
    private const val SIGKILL = 9

    /**
     * Terminations the OS performs from outside the process (watchdog, resource and thermal
     * kills). No in-process handler can catch them, so a MetricKit report of one is never a copy.
     */
    private val EXTERNAL_TERMINATION =
        Regex("0x8badf00d|0xdead10cc|0xc00010ff|0xbad22222|0xbaadca11|SPRINGBOARD|RUNNINGBOARD|FRONTBOARD|watchdog", RegexOption.IGNORE_CASE)

    private val WATCHDOG = Regex("0x8badf00d", RegexOption.IGNORE_CASE)

    /** Watchdog causes by the phrase RunningBoard uses in the termination reason. */
    private val WATCHDOG_CAUSES =
        listOf(
            Regex("scene-create watchdog", RegexOption.IGNORE_CASE) to "scene-create timeout",
            Regex("scene-update watchdog", RegexOption.IGNORE_CASE) to "scene-update timeout",
            Regex("failed to terminate gracefully", RegexOption.IGNORE_CASE) to "failed to terminate",
        )

    private val FIRST_LINE_CLEANUP =
        listOf(
            Regex("<RBSTerminateContext\\|\\s*", RegexOption.IGNORE_CASE) to "",
            Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE) to "",
            Regex("\\b(?:app|application)<[^>]*>(?::\\d+)?", RegexOption.IGNORE_CASE) to "app",
            Regex("\\[app[^\\]]*\\]", RegexOption.IGNORE_CASE) to "app",
            Regex("\\b0x[0-9a-f]{9,}\\b", RegexOption.IGNORE_CASE) to "0x…",
            Regex("\\d+\\.\\d+") to "N",
            Regex("\\b\\d+\\s?(?:ms|s|secs?|seconds?)\\b", RegexOption.IGNORE_CASE) to "N",
            Regex("\\s+") to " ",
        )

    private val EXCEPTION_TYPES =
        mapOf(
            1 to "EXC_BAD_ACCESS",
            2 to "EXC_BAD_INSTRUCTION",
            3 to "EXC_ARITHMETIC",
            4 to "EXC_EMULATION",
            5 to "EXC_SOFTWARE",
            6 to "EXC_BREAKPOINT",
            10 to "EXC_CRASH",
            11 to "EXC_RESOURCE",
            12 to "EXC_GUARD",
            13 to "EXC_CORPSE_NOTIFY",
        )

    private val SIGNALS =
        mapOf(
            4 to "SIGILL",
            5 to "SIGTRAP",
            6 to "SIGABRT",
            7 to "SIGEMT",
            8 to "SIGFPE",
            9 to "SIGKILL",
            10 to "SIGBUS",
            11 to "SIGSEGV",
            12 to "SIGSYS",
            13 to "SIGPIPE",
            15 to "SIGTERM",
        )

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(InProcessCrash.serializer())

    fun signalName(signal: Int?): String? = signal?.let { SIGNALS[it] ?: "signal $it" }

    fun exceptionName(exceptionType: Int?): String? = exceptionType?.let { EXCEPTION_TYPES[it] ?: "exception $it" }

    /** Killed from outside the process: SIGKILL or a watchdog-style termination. */
    fun terminatedExternally(
        signal: Int?,
        terminationReason: String?,
    ): Boolean = signal == SIGKILL || (terminationReason != null && EXTERNAL_TERMINATION.containsMatchIn(terminationReason))

    /**
     * A grouping reason that is the same for every report of one cause: a watchdog cause, else
     * the termination reason without per-report ids, else exception type and signal.
     */
    fun reason(
        terminationReason: String?,
        exceptionType: Int?,
        signal: Int?,
    ): String {
        if (!terminationReason.isNullOrEmpty()) {
            if (WATCHDOG.containsMatchIn(terminationReason)) {
                val cause = WATCHDOG_CAUSES.firstOrNull { (re, _) -> re.containsMatchIn(terminationReason) }
                return if (cause != null) "Watchdog: ${cause.second}" else "Watchdog termination"
            }
            stableTermination(terminationReason).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val exception = exceptionName(exceptionType)
        val sig = signalName(signal)
        return when {
            exception != null && sig != null -> "$exception ($sig)"
            else -> exception ?: sig ?: "MetricKit crash"
        }
    }

    /**
     * A termination reason without the parts that differ on every report: bundle and process
     * ids, UUIDs, long hex values and measured times. Only the first non-blank line is kept.
     */
    private fun stableTermination(reason: String): String {
        val firstLine = reason.lineSequence().firstOrNull { it.isNotBlank() } ?: ""
        return FIRST_LINE_CLEANUP
            .fold(firstLine) { text, (re, replacement) -> text.replace(re, replacement) }
            .trim()
            .take(120)
            .trim()
    }

    /**
     * Removes and returns true for the in-process crash this MetricKit report duplicates: crash
     * time inside the payload window, same build version and signal where both sides know them.
     * A crash with the same signal is preferred over one whose signal is unknown. External
     * terminations are never absorbed. Payload windows are usually a day long, so in practice this
     * matches the same build and signal on the same day; each in-process crash absorbs one report.
     */
    fun absorbDuplicate(
        recent: MutableList<InProcessCrash>,
        windowBegin: Long,
        windowEnd: Long,
        version: String?,
        signal: Int?,
        terminationReason: String?,
    ): Boolean {
        if (terminatedExternally(signal, terminationReason)) return false
        if (windowEnd < windowBegin) return false
        val candidates =
            recent.withIndex().filter { (_, c) ->
                c.epochMillis >= windowBegin - WINDOW_SLACK_MS &&
                    c.epochMillis <= windowEnd + WINDOW_SLACK_MS &&
                    (c.version == null || version == null || c.version == version) &&
                    (c.signal == null || signal == null || c.signal == signal)
            }
        val best = candidates.firstOrNull { (_, c) -> c.signal != null && c.signal == signal } ?: candidates.firstOrNull() ?: return false
        recent.removeAt(best.index)
        return true
    }

    fun decode(raw: String?): MutableList<InProcessCrash> =
        raw?.let { runCatching { json.decodeFromString(listSerializer, it) }.getOrNull() }?.toMutableList() ?: mutableListOf()

    /** The list to persist: entries from the last week, newest [MAX_KEPT]. */
    fun encode(
        recent: List<InProcessCrash>,
        nowMillis: Long,
    ): String {
        val cutoff = nowMillis - KEEP_MS
        val kept = recent.filter { it.epochMillis >= cutoff }.sortedBy { it.epochMillis }.takeLast(MAX_KEPT)
        return json.encodeToString(listSerializer, kept)
    }
}
