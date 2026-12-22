package io.base14.scout.android.instrumentation

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import io.base14.scout.core.ReportIds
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
    /**
     * Reads the exit records since the last launch; how many reports it sent. A record it sends
     * stays unread until its span is exported (ScoutCore.replaySaved), so a launch that dies
     * first leaves it to the next, which sends it again under the same report id.
     */
    fun install(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        var sent = 0
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = app.getSharedPreferences("scout_rum", Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST, 0L)
            val delivered = readDelivered(prefs)
            var newest = last
            // The oldest record sent this launch: every record before it is read.
            var oldestSent: Long? = null
            // Read and not sent (already reported, or from a disabled stretch); after a record
            // still waiting, a later launch must not judge these again.
            val skipped = ArrayList<String>()
            for (info in am.getHistoricalProcessExitReasons(app.packageName, 0, 20)) {
                if (info.timestamp <= last) continue
                if (info.timestamp > newest) newest = info.timestamp
                val key = recordKey(info)
                // Sent by an earlier launch that died before the records after it were read.
                if (key in delivered) continue
                // The process exited while RUM was disabled: never reported.
                if (core.occurredWhileDisabled(info.timestamp)) {
                    skipped.add(key)
                    continue
                }
                val emit: (() -> Unit)? =
                    when (info.reason) {
                        ApplicationExitInfo.REASON_CRASH_NATIVE ->
                            if (!core.crashAlreadyReported(info.timestamp, CRASH_DEDUP_WINDOW_MS)) {
                                { emitCrash(info, ScoutSpans.NATIVE_CRASH, "native_signal") }
                            } else {
                                null
                            }
                        ApplicationExitInfo.REASON_CRASH ->
                            if (!core.crashAlreadyReported(info.timestamp, CRASH_DEDUP_WINDOW_MS)) {
                                // No stack: the OS records none for a JVM crash. Named as scout-react
                                // names it, so the crash view explains why the stack is missing.
                                {
                                    emitCrash(info, ScoutSpans.NATIVE_CRASH, "jvm_crash")
                                    core.markCrashReported(info.timestamp)
                                }
                            } else {
                                null
                            }
                        // The watchdog reported this hang: in-process, or saved and replayed this launch.
                        ApplicationExitInfo.REASON_ANR ->
                            if (!AnrInstrumentation.replayedHangCovers(info.pid, info.timestamp) &&
                                !core.anrExitAlreadyReported(info.timestamp, info.pid)
                            ) {
                                { emitAnr(info) }
                            } else {
                                null
                            }
                        else -> null
                    }
                if (emit == null) {
                    skipped.add(key)
                    continue
                }
                val id = reportIdOf(info)
                val wasSent =
                    core.replaySaved(emit) {
                        markDelivered(prefs, listOf(key), now = true)
                        core.forgetReplayContext(id)
                    }
                if (wasSent) {
                    sent++
                    oldestSent = minOf(oldestSent ?: info.timestamp, info.timestamp)
                }
            }
            val upTo = readUpTo(last, newest, oldestSent)
            // Unless nothing waits: then they are all at or before upTo and never read again.
            if (oldestSent != null && skipped.isNotEmpty()) markDelivered(prefs, skipped, now = false)
            prefs.edit().putLong(KEY_LAST, upTo).apply()
            pruneDelivered(prefs, upTo)
            // Every earlier process's exit records are read now; a reused pid must not find its hangs.
            core.pruneInProcessHangs(android.os.Process.myPid())
        }
        return sent
    }

    private fun recordKey(info: ApplicationExitInfo) = "${info.timestamp}:${info.pid}"

    private fun reportIdOf(info: ApplicationExitInfo) =
        ReportIds.of("exit", core.identity.anonymousId, info.pid.toString(), info.timestamp.toString())

    private fun readDelivered(prefs: android.content.SharedPreferences): Set<String> =
        synchronized(deliveredLock) { prefs.getStringSet(KEY_DELIVERED, null)?.toSet().orEmpty() }

    /** [now]: written before returning (the exporter's thread, once the record's span is out). */
    private fun markDelivered(
        prefs: android.content.SharedPreferences,
        keys: Collection<String>,
        now: Boolean,
    ) {
        synchronized(deliveredLock) {
            val all = prefs.getStringSet(KEY_DELIVERED, null)?.toMutableSet() ?: mutableSetOf()
            all.addAll(keys)
            val edit = prefs.edit().putStringSet(KEY_DELIVERED, all)
            if (now) edit.commit() else edit.apply()
        }
    }

    /** Records at or before [readUpTo] are never read again: their delivered marks go. */
    private fun pruneDelivered(
        prefs: android.content.SharedPreferences,
        readUpTo: Long,
    ) {
        synchronized(deliveredLock) {
            val all = prefs.getStringSet(KEY_DELIVERED, null) ?: return
            val rest = stillUnread(all, readUpTo)
            if (rest.size == all.size) return
            prefs.edit().apply { if (rest.isEmpty()) remove(KEY_DELIVERED) else putStringSet(KEY_DELIVERED, rest) }.apply()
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
                CRASH_REPORT_ID to reportIdOf(info),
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
        val id = reportIdOf(info)
        // What the process before this one left, as when the record was first sent.
        val context =
            core.replayContext(id) {
                buildMap {
                    put(ScoutAttributes.SCREEN_NAME, previousScreen ?: core.lastPersistedScreenName() ?: "")
                    put(ScoutAttributes.BREADCRUMBS, core.breadcrumbs.previousSessionJson)
                    core.lastPersistedSessionAttrs()?.forEach { (k, v) -> put(PERSISTED_SESSION_PREFIX + k, v.toString()) }
                }
            }
        val screen = context[ScoutAttributes.SCREEN_NAME] ?: ""
        val attrs =
            mutableMapOf<String, Any>(
                // The record doesn't say how long the app hung: 0, as before.
                ScoutAttributes.ANR_DURATION to "0.0",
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
                ANR_REPORT_ID to id,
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
        context[ScoutAttributes.BREADCRUMBS]?.takeIf { it.isNotBlank() && it != "[]" }
            ?.let { attrs[ScoutAttributes.BREADCRUMBS] = it }
        // The session running when the OS killed the app; else the last persisted one, as before.
        val session = core.sessionAttrsAt(info.timestamp)
        if (ScoutAttributes.SESSION_ID !in session) {
            for ((k, v) in context) if (k.startsWith(PERSISTED_SESSION_PREFIX)) attrs[k.removePrefix(PERSISTED_SESSION_PREFIX)] = v
        }
        attrs.putAll(session)
        core.emit(ScoutSpans.ANR, attrs, errorMessage = ANR_MESSAGE)
    }

    private fun readTrace(info: ApplicationExitInfo): String? =
        runCatching {
            info.traceInputStream?.bufferedReader()?.use { it.readText().take(MAX_TOMBSTONE_BYTES) }
        }.getOrNull()

    companion object {
        /**
         * The newest record time read for good: up to just before the oldest record sent this
         * launch (it waits for its export; the next launch reads from there and skips those already
         * delivered), else every record. Never back past [last].
         */
        internal fun readUpTo(
            last: Long,
            newest: Long,
            oldestSent: Long?,
        ): Long = maxOf(last, oldestSent?.let { it - 1 } ?: newest)

        /** The delivered marks ("<timestamp>:<pid>") of records after [readUpTo]; the rest are never read again. */
        internal fun stillUnread(
            delivered: Set<String>,
            readUpTo: Long,
        ): Set<String> = delivered.filter { (it.substringBefore(':').toLongOrNull() ?: 0L) > readUpTo }.toSet()

        private const val KEY_LAST = "scout.last_exit_ts"

        /** "<timestamp>:<pid>" of records after [KEY_LAST] already delivered. */
        private const val KEY_DELIVERED = "scout.exit_delivered"
        private const val CRASH_REPORT_ID = "crash.report_id"
        private const val ANR_REPORT_ID = "anr.report_id"
        private const val PERSISTED_SESSION_PREFIX = "persisted."
        private val deliveredLock = Any()
        private const val MAX_TOMBSTONE_BYTES = 128_000
        private const val CRASH_DEDUP_WINDOW_MS = 10_000L

        /** The watchdog's message too, so both records of a hang share a title. */
        private const val ANR_MESSAGE = "Application Not Responding"
        private const val ANR_DESCRIPTION = "anr.description"
    }
}
