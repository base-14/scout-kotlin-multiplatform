package io.base14.scout.android.instrumentation

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.platform.isoUtc
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans

internal class ExitInfoInstrumentation(
    private val app: Application,
    private val core: ScoutCore,
    /** The screen the previous process was last on, read before this launch's own replaced it. */
    private val previousScreen: String? = null,
) {
    fun install() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = app.getSharedPreferences("scout_rum", Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST, 0L)
            var newest = last
            var reported = false
            for (info in am.getHistoricalProcessExitReasons(app.packageName, 0, 20)) {
                if (info.timestamp <= last) continue
                if (info.timestamp > newest) newest = info.timestamp
                // The process exited while RUM was disabled: never reported.
                if (core.occurredWhileDisabled(info.timestamp)) continue
                when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE ->
                        if (!core.crashAlreadyReported(info.timestamp, CRASH_DEDUP_WINDOW_MS)) {
                            emitCrash(info, ScoutSpans.NATIVE_CRASH, "native_signal")
                            reported = true
                        }
                    ApplicationExitInfo.REASON_CRASH ->
                        if (!core.crashAlreadyReported(info.timestamp, CRASH_DEDUP_WINDOW_MS)) {
                            // No stack: the OS records none for a JVM crash. Named as scout-react
                            // names it, so the crash view explains why the stack is missing.
                            emitCrash(info, ScoutSpans.NATIVE_CRASH, "jvm_crash")
                            core.markCrashReported(info.timestamp)
                            reported = true
                        }
                    // The watchdog reported this hang: in-process, or saved and replayed this launch.
                    ApplicationExitInfo.REASON_ANR ->
                        if (!AnrInstrumentation.replayedHangCovers(info.pid, info.timestamp) &&
                            !core.anrExitAlreadyReported(info.timestamp, info.pid)
                        ) {
                            emitAnr(info)
                            reported = true
                        }
                }
            }
            prefs.edit().putLong(KEY_LAST, newest).apply()
            // Marked read: until exported, these reports live only in memory.
            if (reported) core.forceFlush()
            // Every earlier process's exit records are read now; a reused pid must not find its hangs.
            core.pruneInProcessHangs(android.os.Process.myPid())
        }
    }

    private fun emitCrash(
        info: ApplicationExitInfo,
        spanName: String,
        type: String,
    ) {
        core.emit(
            spanName,
            mapOf(
                ScoutAttributes.CRASH_TYPE to type,
                ScoutAttributes.CRASH_REASON to (info.description ?: "exit reason ${info.reason}"),
                ScoutAttributes.CRASH_SOURCE to "exit_info",
                ScoutAttributes.CRASH_TIMESTAMP to isoUtc(info.timestamp),
                "crash.importance" to info.importance,
                "crash.pss_kb" to info.pss,
                "crash.rss_kb" to info.rss,
            ) + core.sessionAttrsAt(info.timestamp),
            errorMessage = info.description ?: "crash (ApplicationExitInfo)",
        )
    }

    private fun emitAnr(info: ApplicationExitInfo) {
        val tombstone = readTrace(info)
        val screen = previousScreen ?: core.lastPersistedScreenName() ?: ""
        val attrs =
            mutableMapOf<String, Any>(
                // No anr.duration: the record doesn't say how long the app hung (this used to send 0).
                ScoutAttributes.ANR_THRESHOLD to "5.0",
                // The OS's description names the activity and window by per-event ids, so as the
                // title it made every record its own crash group. It stays in crash.reason.
                ScoutAttributes.CRASH_REASON to (info.description ?: "ANR"),
                ANR_DESCRIPTION to (info.description ?: ""),
                ScoutAttributes.CRASH_TIMESTAMP to isoUtc(info.timestamp),
                ScoutAttributes.CRASH_TYPE to "anr",
                ScoutAttributes.ANR_SOURCE to "exit_info",
                ScoutAttributes.ERROR_MESSAGE to ANR_MESSAGE,
                ScoutAttributes.CRASH_LAST_SCREEN to screen,
                ScoutAttributes.SCREEN_NAME to screen,
            )
        if (!tombstone.isNullOrBlank()) {
            attrs["crash.tombstone"] = tombstone
            val threads = AnrTombstone.parse(tombstone)
            if (threads.isNotEmpty()) {
                attrs[ScoutAttributes.ANR_THREADS_JSON] = AnrTombstone.toJson(threads)
                attrs[ScoutAttributes.ANR_THREAD_COUNT] = threads.size
                AnrTombstone.mainStack(threads)?.let { attrs[ScoutAttributes.ANR_MAIN_THREAD_STACK] = it }
            }
        }
        core.breadcrumbs.previousSessionJson.takeIf { it.isNotBlank() && it != "[]" }
            ?.let { attrs[ScoutAttributes.BREADCRUMBS] = it }
        // The session running when the OS killed the app; else the last persisted one, as before.
        val session = core.sessionAttrsAt(info.timestamp)
        if (ScoutAttributes.SESSION_ID !in session) core.lastPersistedSessionAttrs()?.let { attrs.putAll(it) }
        attrs.putAll(session)
        core.emit(ScoutSpans.ANR, attrs, errorMessage = ANR_MESSAGE)
    }

    private fun readTrace(info: ApplicationExitInfo): String? =
        runCatching {
            info.traceInputStream?.bufferedReader()?.use { it.readText().take(MAX_TOMBSTONE_BYTES) }
        }.getOrNull()

    companion object {
        private const val KEY_LAST = "scout.last_exit_ts"
        private const val MAX_TOMBSTONE_BYTES = 128_000
        private const val CRASH_DEDUP_WINDOW_MS = 10_000L

        /** The watchdog's message too, so both records of a hang share a title. */
        private const val ANR_MESSAGE = "Application Not Responding"
        private const val ANR_DESCRIPTION = "anr.description"
    }
}
