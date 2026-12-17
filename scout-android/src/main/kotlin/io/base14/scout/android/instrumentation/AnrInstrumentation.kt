package io.base14.scout.android.instrumentation

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.base14.scout.android.internal.AndroidKeyValueStore
import io.base14.scout.android.internal.CurrentScreen
import io.base14.scout.android.internal.secondsString
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The ANR watchdog. A hang is noticed when it crosses the threshold (its main-thread stack is
 * taken then) and reported when the main thread answers again, with its whole length in
 * anr.duration and the span running from its start to its end. A hang the app doesn't survive is
 * saved while it lasts and reported on the next launch, up to when it was last seen hung.
 */
internal class AnrInstrumentation(
    app: Application,
    private val core: ScoutCore,
) {
    private val thresholdMs = core.config.anrThresholdMs

    private val pollIntervalMs = (thresholdMs / 5).coerceIn(200L, 1_000L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val store = AndroidKeyValueStore(app, STORE_NAME)

    @Volatile private var running = true

    fun install() {
        // Taken before the watchdog starts, which saves its own hang under the same key.
        val unfinished = runCatching { takeUnfinishedHangs() }.getOrDefault(emptyList())
        if (unfinished.isNotEmpty()) core.runWhenEnabled { runCatching { reportUnfinishedHangs(unfinished) } }
        val watchdog =
            Thread {
                val responded = AtomicBoolean(true)
                val answeredAt = AtomicLong(0L)
                var pingUptime = 0L
                var pingEpoch = 0L
                var blockedFor = 0L
                var noticed = false
                var hang: UnfinishedHang? = null
                while (running) {
                    if (responded.compareAndSet(true, false)) {
                        // The main thread answered: the hang noticed last is over.
                        hang?.let { h -> runCatching { hangEnded(h, answeredAt.get() - pingUptime) } }
                        hang = null
                        blockedFor = 0L
                        noticed = false
                        pingUptime = SystemClock.uptimeMillis()
                        pingEpoch = System.currentTimeMillis()
                        mainHandler.post {
                            answeredAt.set(SystemClock.uptimeMillis())
                            responded.set(true)
                        }
                    } else {
                        blockedFor += pollIntervalMs
                        if (blockedFor >= thresholdMs) {
                            val h = hang
                            if (h != null) {
                                runCatching { hangContinues(h) }
                            } else if (!noticed) {
                                noticed = true
                                hang = runCatching { hangStarted(pingEpoch, SystemClock.uptimeMillis() - pingUptime) }.getOrNull()
                            }
                        }
                    }
                    Thread.sleep(pollIntervalMs)
                }
            }
        watchdog.isDaemon = true
        watchdog.name = "scout-anr-watchdog"
        watchdog.start()
    }

    /** The hang crossed the threshold, [elapsedMs] after [startMillis]: its stack, saved until it ends. */
    private fun hangStarted(
        startMillis: Long,
        elapsedMs: Long,
    ): UnfinishedHang? {
        if (!core.isEnabled || crashing()) return null
        // Suspends only the main thread to read its stack. Reading every thread's stack makes ART
        // suspend them all, and ART aborts the process if one fails to suspend in time. The OS's
        // ANR record has the full dump. No anr.thread_count: it would not be the process's count.
        val stack = AnrStackCapture.capture(Looper.getMainLooper().thread)
        // Checked again after the stack capture: the crash may have started meanwhile.
        if (crashing()) return null
        core.addBreadcrumb("anr", "App not responding: ${elapsedMs}ms")
        val hang =
            UnfinishedHang(
                startMillis = startMillis,
                lastSeenMillis = startMillis + elapsedMs,
                detectionMs = elapsedMs,
                mainStack = stack.mainStack,
                threadsJson = stack.threadsJson,
                screenName = CurrentScreen.name ?: core.lastPersistedScreenName() ?: "",
                pid = android.os.Process.myPid(),
            )
        store.putStringDurable(KEY_HANG, hang.toJson().toString())
        return hang
    }

    private fun hangContinues(hang: UnfinishedHang) {
        store.putString(KEY_SEEN, UnfinishedHang.seenValue(hang.startMillis, System.currentTimeMillis()))
    }

    /** The main thread answered [durationMs] after the hang began. */
    private fun hangEnded(
        hang: UnfinishedHang,
        durationMs: Long,
    ) {
        store.remove(KEY_SEEN)
        store.removeDurable(KEY_HANG)
        // Disabled meanwhile: nothing is sent.
        if (!core.isEnabled) return
        val ended = hang.copy(lastSeenMillis = hang.startMillis + maxOf(durationMs, hang.detectionMs))
        emitHang(ended, recovered = true, extra = emptyMap(), breadcrumbs = core.breadcrumbs.toJson())
        // Exit info reports the OS's ANR kill on the next launch; this span must be out first.
        core.flushAfterInProcessAnr(ended.startMillis, ended.durationMs, ended.pid)
        // It is over: a later ANR kill of this process is another hang.
        core.markInProcessHangRecovered()
    }

    /** Moves the hang the previous process was in when it died to those still to report. */
    private fun takeUnfinishedHangs(): List<UnfinishedHang> {
        val earlier = UnfinishedHang.decodeList(store.getString(KEY_UNFINISHED))
        val last =
            UnfinishedHang.decode(store.getString(KEY_HANG))
                ?.let { UnfinishedHang.withSeen(it, store.getString(KEY_SEEN)) }
                ?: return earlier
        val all = earlier + last
        store.putStringDurable(KEY_UNFINISHED, UnfinishedHang.encodeList(all))
        store.remove(KEY_SEEN)
        store.removeDurable(KEY_HANG)
        return all
    }

    /** Hangs earlier processes didn't survive, each in the session it happened in. */
    private fun reportUnfinishedHangs(hangs: List<UnfinishedHang>) {
        for (hang in hangs) {
            if (core.occurredWhileDisabled(hang.startMillis)) continue
            // The hang explains its process's death: no app_unclean_exit for it, and exit info
            // skips the OS's ANR record of that process (see [replayedHangCovers]).
            core.noteDeathReported(hang.lastSeenMillis)
            synchronized(replayedHangs) { replayedHangs.add(hang) }
            emitHang(
                hang,
                recovered = false,
                extra = core.sessionAttrsAt(hang.startMillis) + (ANR_DELIVERY to "next_launch"),
                breadcrumbs = core.breadcrumbs.previousSessionJson,
            )
            core.flushAfterInProcessAnr(hang.startMillis, hang.durationMs, hang.pid)
        }
        store.removeDurable(KEY_UNFINISHED)
    }

    private fun emitHang(
        hang: UnfinishedHang,
        recovered: Boolean,
        extra: Map<String, Any>,
        breadcrumbs: String,
    ) {
        val message = "Application Not Responding"
        val attrs =
            mutableMapOf<String, Any>(
                // The whole hang; up to when it was last seen when the app died in it.
                ScoutAttributes.ANR_DURATION to secondsString(hang.durationMs),
                ScoutAttributes.ANR_THRESHOLD to secondsString(thresholdMs),
                // How long after its start the watchdog noticed it (what anr.duration used to be).
                ANR_DETECTION_MS to hang.detectionMs,
                // False when the app ended while hung (scout-ios's name).
                ANR_RECOVERED to recovered.toString(),
                ScoutAttributes.SCREEN_NAME to hang.screenName,
                ScoutAttributes.ANR_MAIN_THREAD_STACK to hang.mainStack,
                ScoutAttributes.ANR_THREADS_JSON to hang.threadsJson,
                ScoutAttributes.CRASH_TYPE to "anr",
                ScoutAttributes.ERROR_MESSAGE to message,
                ScoutAttributes.ANR_SOURCE to "watchdog",
            )
        if (breadcrumbs.isNotBlank() && breadcrumbs != "[]") attrs[ScoutAttributes.BREADCRUMBS] = breadcrumbs
        attrs.putAll(extra)
        val start = hang.startMillis * 1_000_000L
        core.emit(
            ScoutSpans.ANR,
            attrs,
            startNanos = start,
            endNanos = start + hang.durationMs * 1_000_000L,
            errorMessage = message,
        )
    }

    /** A JVM or native crash is being handled: the main thread is stopped in it, not hung. */
    private fun crashing() = CrashInstrumentation.crashing || NativeCrashHandler.handlingCrash()

    companion object {
        private const val STORE_NAME = "scout_anr"
        private const val KEY_HANG = "scout.anr.hang"
        private const val KEY_SEEN = "scout.anr.hang_seen"
        private const val KEY_UNFINISHED = "scout.anr.unfinished_hangs"
        private const val ANR_DETECTION_MS = "anr.detection_ms"
        private const val ANR_RECOVERED = "anr.recovered"
        private const val ANR_DELIVERY = "anr.delivery"

        private val replayedHangs = ArrayList<UnfinishedHang>()

        /**
         * True when a hang replayed this launch is the one the OS killed [pid] for at
         * [exitMillis]: its ANR exit record would report the same hang again.
         */
        fun replayedHangCovers(
            pid: Int,
            exitMillis: Long,
        ): Boolean = synchronized(replayedHangs) { replayedHangs.any { it.pid == pid && exitMillis >= it.startMillis } }
    }
}
