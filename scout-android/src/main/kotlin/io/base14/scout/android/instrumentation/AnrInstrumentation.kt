package io.base14.scout.android.instrumentation

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.base14.scout.android.internal.CurrentScreen
import io.base14.scout.android.internal.secondsString
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class AnrInstrumentation(private val core: ScoutCore) {
    private val thresholdMs = core.config.anrThresholdMs

    private val pollIntervalMs = (thresholdMs / 5).coerceIn(200L, 1_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var running = true

    fun install() {
        val watchdog =
            Thread {
                val responded = AtomicBoolean(true)
                val answeredAt = AtomicLong(0L)
                val timing = HangTiming()
                var blockedFor = 0L
                var reported = false
                while (running) {
                    if (responded.compareAndSet(true, false)) {
                        // The main thread answered: the hang reported last is over.
                        if (reported) {
                            runCatching { core.markInProcessHangRecovered() }
                            timing.answered(answeredAt.get())?.let { runCatching { reportEnd(it) } }
                        }
                        blockedFor = 0L
                        reported = false
                        timing.pinged(SystemClock.uptimeMillis())
                        mainHandler.post {
                            answeredAt.set(SystemClock.uptimeMillis())
                            responded.set(true)
                        }
                    } else {
                        blockedFor += pollIntervalMs
                        if (blockedFor >= thresholdMs && !reported) {
                            val stalled = blockedFor
                            runCatching { report(stalled)?.let(timing::reported) }
                            reported = true
                        }
                    }
                    Thread.sleep(pollIntervalMs)
                }
            }
        watchdog.isDaemon = true
        watchdog.name = "scout-anr-watchdog"
        watchdog.start()
    }

    /** Reports the hang; its anr.id, or null when nothing was sent. */
    private fun report(blockedMs: Long): String? {
        if (!core.isEnabled || crashing()) return null
        // Suspends only the main thread to read its stack. Reading every thread's stack makes ART
        // suspend them all, and ART aborts the process if one fails to suspend in time. The OS's
        // ANR record has the full dump. No anr.thread_count: it would not be the process's count.
        val stack = AnrStackCapture.capture(Looper.getMainLooper().thread)
        // Checked again after the stack capture: the crash may have started meanwhile.
        if (crashing()) return null
        val reportedAt = System.currentTimeMillis()
        val anrId = randomUuidString()
        core.addBreadcrumb("anr", "App not responding: ${blockedMs}ms")
        val message = "Application Not Responding"
        core.emit(
            ScoutSpans.ANR,
            mapOf(
                ScoutAttributes.ANR_DURATION to secondsString(blockedMs),
                ScoutAttributes.ANR_THRESHOLD to secondsString(thresholdMs),
                ScoutAttributes.SCREEN_NAME to (CurrentScreen.name ?: core.lastPersistedScreenName() ?: ""),
                ScoutAttributes.ANR_MAIN_THREAD_STACK to stack.mainStack,
                ScoutAttributes.ANR_THREADS_JSON to stack.threadsJson,
                ScoutAttributes.BREADCRUMBS to core.breadcrumbs.toJson(),
                ScoutAttributes.CRASH_TYPE to "anr",
                ScoutAttributes.ERROR_MESSAGE to message,
                ScoutAttributes.ANR_SOURCE to "watchdog",
                ANR_ID to anrId,
            ),
            errorMessage = message,
        )
        // Exit info reports the OS's ANR kill on the next launch; this span must be out first.
        core.flushAfterInProcessAnr(reportedAt - blockedMs, blockedMs, android.os.Process.myPid())
        return anrId
    }

    /**
     * The reported hang is over: an `anr_end` span spanning the whole hang, joined to its `anr`
     * span by anr.id. The `anr` span's anr.duration is only the time to detection. Not an error,
     * and not counted as an ANR. None is sent when the process dies hung.
     */
    private fun reportEnd(ended: HangTiming.Ended) {
        if (!core.isEnabled) return
        // Uptime excludes deep sleep; the span is placed on the wall clock by its end.
        val endEpochMs = System.currentTimeMillis() - (SystemClock.uptimeMillis() - ended.endUptimeMs)
        val startEpochMs = endEpochMs - ended.durationMs
        core.emit(
            ANR_END,
            mapOf(
                ANR_ID to ended.anrId,
                ANR_HANG_DURATION_MS to ended.durationMs,
                ScoutAttributes.ANR_SOURCE to "watchdog",
                ScoutAttributes.SCREEN_NAME to (CurrentScreen.name ?: core.lastPersistedScreenName() ?: ""),
            ),
            startNanos = startEpochMs * 1_000_000L,
            endNanos = endEpochMs * 1_000_000L,
        )
    }

    /** A JVM or native crash is being handled: the main thread is stopped in it, not hung. */
    private fun crashing() = CrashInstrumentation.crashing || NativeCrashHandler.handlingCrash()

    private companion object {
        const val ANR_END = "anr_end"
        const val ANR_ID = "anr.id"
        const val ANR_HANG_DURATION_MS = "anr.hang_duration_ms"
    }
}
