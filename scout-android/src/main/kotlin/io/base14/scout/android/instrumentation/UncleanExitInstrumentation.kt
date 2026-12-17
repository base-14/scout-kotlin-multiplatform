package io.base14.scout.android.instrumentation

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.base14.scout.core.ScoutCore

/**
 * `app_unclean_exit`, as scout-react sends it: the main process keeps a marker while in the
 * foreground and clears it on the way to the background. A marker still set at the next launch
 * means the process died in the foreground; when no crash handler reported that death (low-memory
 * and resource kills, deaths before a handler could write, anything before Android 11's exit
 * info), it is reported once, in the session that died. Not a crash: not error-class.
 *
 * Known false positives: before Android 11 (no exit record to check), a swipe from recents within
 * ProcessLifecycleOwner's 700 ms stop delay, and a debugger attached after launch.
 */
internal class UncleanExitInstrumentation(
    private val app: Application,
    private val core: ScoutCore,
) : DefaultLifecycleObserver {
    fun install() {
        // ProcessLifecycleOwner only takes observers on the main thread; Scout may start off it.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        } else {
            Handler(Looper.getMainLooper()).post { runCatching { ProcessLifecycleOwner.get().lifecycle.addObserver(this) } }
        }
    }

    override fun onStart(owner: LifecycleOwner) = core.markForeground()

    override fun onStop(owner: LifecycleOwner) = core.markBackground()

    /** Runs after the JVM crash replay, NDK drain and exit info, so the deaths they reported are known. */
    fun reportUncleanExit() {
        val exit = core.takeUncleanExit() ?: return
        var reasonName: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val records = runCatching { exitRecords() }.getOrNull()
            if (records != null) {
                reasonName = osReasonFor(records, exit.pid, exit.processName, exit.foregroundSinceMillis) ?: return
            }
        }
        core.emitUncleanExit(exit, reasonName)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun exitRecords(): List<ExitRecord> {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.getHistoricalProcessExitReasons(app.packageName, 0, 20)
            .map { ExitRecord(it.pid, it.processName, it.reason, it.status, it.timestamp) }
    }

    /** What decides an exit record's verdict, apart from the platform class (testable on the JVM). */
    data class ExitRecord(
        val pid: Int,
        val processName: String?,
        val reason: Int,
        val status: Int,
        val timestamp: Long,
    )

    companion object {
        /**
         * The `crash.os_reason_name` to report the dead process's unclean exit with, or null when
         * it is not one. Only a record of the marker's own [pid] from after it came to the
         * foreground ([since]) counts, so a reused pid's older record can't. None (the device
         * rebooted, or the record aged out) means no unclean exit: Android records every death of
         * a process it ran.
         */
        fun osReasonFor(
            records: List<ExitRecord>,
            pid: Int?,
            processName: String?,
            since: Long,
        ): String? {
            val record =
                records.firstOrNull {
                    it.pid == pid && it.timestamp >= since && (processName == null || it.processName == processName)
                } ?: return null
            return reasonName(record.reason).takeIf { isUncleanExit(record.reason, record.status) }
        }

        /**
         * False for exits that are no crash (the user or the system stopping or updating the app,
         * or the app exiting on purpose) and for crashes and ANRs, which exit info and the crash
         * handlers report themselves.
         */
        fun isUncleanExit(
            reason: Int,
            status: Int,
        ): Boolean =
            when (reason) {
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_ANR,
                ApplicationExitInfo.REASON_USER_REQUESTED,
                ApplicationExitInfo.REASON_USER_STOPPED,
                ApplicationExitInfo.REASON_PERMISSION_CHANGE,
                ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
                ApplicationExitInfo.REASON_PACKAGE_UPDATED,
                -> false
                ApplicationExitInfo.REASON_EXIT_SELF -> status != 0
                else -> true
            }

        fun reasonName(reason: Int): String =
            when (reason) {
                ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
                ApplicationExitInfo.REASON_SIGNALED -> "signaled"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
                ApplicationExitInfo.REASON_CRASH -> "crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
                ApplicationExitInfo.REASON_ANR -> "anr"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
                ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
                ApplicationExitInfo.REASON_OTHER -> "other"
                ApplicationExitInfo.REASON_FREEZER -> "freezer"
                ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
                ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
                else -> "unknown"
            }
    }
}
