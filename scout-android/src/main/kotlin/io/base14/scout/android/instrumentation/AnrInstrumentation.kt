package io.base14.scout.android.instrumentation

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.base14.scout.android.internal.AndroidKeyValueStore
import io.base14.scout.android.internal.CrossProcessOwner
import io.base14.scout.android.internal.CurrentScreen
import io.base14.scout.android.internal.secondsString
import io.base14.scout.core.ReportIds
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The ANR watchdog. A hang is noticed when it crosses the threshold (its main-thread stack is
 * taken then) and reported when the main thread answers again, with its whole length in
 * anr.duration and the span running from its start to its end. [HangLedger] keeps it on disk
 * meanwhile, so a hang the app doesn't survive is reported on the next launch.
 */
internal class AnrInstrumentation(
    app: Application,
    private val core: ScoutCore,
) {
    private val thresholdMs = core.config.anrThresholdMs

    private val pollIntervalMs = (thresholdMs / 5).coerceIn(200L, 1_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val ledger =
        HangLedger(
            store = AndroidKeyValueStore(app, STORE_NAME),
            seenStore = AndroidKeyValueStore(app, SEEN_STORE_NAME),
            persist = runCatching { CrossProcessOwner.isMainProcess(app) }.getOrDefault(false),
            sink = CoreSink(),
        )

    @Volatile private var running = true

    fun install() {
        // Before the watchdog starts, which saves its own hang under the same keys.
        runCatching { ledger.takeUnfinished() }
        current = ledger
        val watchdog = Thread(::watch)
        watchdog.isDaemon = true
        watchdog.name = "scout-anr-watchdog"
        watchdog.start()
    }

    /**
     * Reports the hangs earlier processes didn't get out. Called once the crash replays have run
     * (see [HangLedger.replay]). The number of reports.
     */
    fun replayUnfinished(): Int = runCatching { ledger.replay() }.getOrDefault(0)

    private fun watch() {
        val responded = AtomicBoolean(true)
        val answeredAt = AtomicLong(0L)
        // elapsedRealtime throughout, as scout-ios and scout-react (see [WatchdogTimer]).
        val timer = WatchdogTimer(pollIntervalMs, OVERSLEEP_SLACK_MS)
        var pingEpoch = 0L
        var noticed = false
        var hang: UnfinishedHang? = null
        while (running) {
            if (responded.compareAndSet(true, false)) {
                // The main thread answered: the hang noticed last is over.
                hang?.let { h ->
                    val length = timer.hungFor(answeredAt.get()).coerceAtLeast(h.detectionMs)
                    runCatching { hangEnded(h.copy(lastSeenMillis = h.startMillis + length)) }
                }
                hang = null
                noticed = false
                timer.pinged(SystemClock.elapsedRealtime())
                pingEpoch = System.currentTimeMillis()
                mainHandler.post {
                    answeredAt.set(SystemClock.elapsedRealtime())
                    responded.set(true)
                }
            } else {
                val now = SystemClock.elapsedRealtime()
                timer.unanswered(now)
                if (timer.blockedMs >= thresholdMs) {
                    val hungFor = timer.hungFor(now)
                    val h = hang
                    if (h != null) {
                        runCatching { ledger.continues(h, h.startMillis + hungFor) }
                    } else if (!noticed) {
                        noticed = true
                        hang = runCatching { hangStarted(pingEpoch, hungFor) }.getOrNull()
                    }
                }
            }
            val sleptFrom = SystemClock.elapsedRealtime()
            Thread.sleep(pollIntervalMs)
            timer.slept(SystemClock.elapsedRealtime() - sleptFrom - pollIntervalMs, responded.get())
        }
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
        ledger.started(hang)
        return hang
    }

    private fun hangEnded(hang: UnfinishedHang) {
        // Disabled meanwhile: nothing is sent, nothing kept.
        if (!core.isEnabled) {
            ledger.discard()
            return
        }
        ledger.ended(hang)
    }

    /** A JVM or native crash is being handled: the main thread is stopped in it, not hung. */
    private fun crashing() = CrashInstrumentation.crashing || NativeCrashHandler.handlingCrash()

    private inner class CoreSink : HangLedger.Sink {
        override fun occurredWhileDisabled(epochMillis: Long) = core.occurredWhileDisabled(epochMillis)

        override fun crashReportedBetween(
            fromMillis: Long,
            toMillis: Long,
        ): Boolean {
            val half = (toMillis - fromMillis) / 2
            return core.crashAlreadyReported(fromMillis + half, half + 1)
        }

        override fun noteDeathReported(epochMillis: Long) = core.noteDeathReported(epochMillis)

        override fun emit(
            hang: UnfinishedHang,
            live: Boolean,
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
                    ANR_RECOVERED to hang.recovered.toString(),
                    ScoutAttributes.SCREEN_NAME to hang.screenName,
                    ScoutAttributes.ANR_MAIN_THREAD_STACK to hang.mainStack,
                    ScoutAttributes.ANR_THREADS_JSON to hang.threadsJson,
                    ScoutAttributes.BREADCRUMBS to if (live) core.breadcrumbs.toJson() else core.breadcrumbs.previousSessionJson,
                    ScoutAttributes.CRASH_TYPE to "anr",
                    ScoutAttributes.ERROR_MESSAGE to message,
                    ScoutAttributes.ANR_SOURCE to "watchdog",
                    // The same on every launch that sends this hang (live, then again if the
                    // process died before the export was confirmed).
                    ANR_REPORT_ID to reportIdOf(hang),
                )
            if (!live) {
                attrs.putAll(core.sessionAttrsAt(hang.startMillis))
                attrs[ANR_DELIVERY] = "next_launch"
                // The breadcrumbs of the process before the first launch that sent it.
                core.replayContext(reportIdOf(hang)) { mapOf(ScoutAttributes.BREADCRUMBS to core.breadcrumbs.previousSessionJson) }
                    .forEach { (k, v) -> attrs[k] = v }
            }
            val start = hang.startMillis * 1_000_000L
            core.emit(
                ScoutSpans.ANR,
                attrs,
                startNanos = start,
                endNanos = start + hang.durationMs * 1_000_000L,
                errorMessage = message,
            )
        }

        override fun flushLive(
            hang: UnfinishedHang,
            onDelivered: () -> Unit,
        ) {
            // Exit info reports the OS's ANR kill on the next launch; this span must be out first.
            core.flushAfterInProcessAnr(hang.startMillis, hang.durationMs, hang.pid, onDelivered)
            // It is over: a later ANR kill of this process is another hang.
            core.markInProcessHangRecovered()
        }

        override fun replay(
            hang: UnfinishedHang,
            delete: () -> Unit,
        ) {
            core.replaySaved(emit = { emit(hang, live = false) }) {
                delete()
                core.forgetReplayContext(reportIdOf(hang))
            }
        }

        private fun reportIdOf(hang: UnfinishedHang) = ReportIds.of("anr", core.identity.anonymousId, hang.pid.toString(), hang.startMillis.toString())
    }

    companion object {
        private const val STORE_NAME = "scout_anr"
        private const val SEEN_STORE_NAME = "scout_anr_seen"
        private const val ANR_DETECTION_MS = "anr.detection_ms"
        private const val ANR_RECOVERED = "anr.recovered"
        private const val ANR_DELIVERY = "anr.delivery"
        private const val ANR_REPORT_ID = "anr.report_id"

        /** How much later than asked a sleep may end before it counts as the process being paused. */
        private const val OVERSLEEP_SLACK_MS = 1_000L

        @Volatile private var current: HangLedger? = null

        /**
         * ANR tracking is off: nothing will replay the hangs an earlier run left, so they are
         * dropped rather than kept on disk. Main process only, as only it keeps hangs.
         */
        fun clearUnfinished(app: Application) {
            if (!runCatching { CrossProcessOwner.isMainProcess(app) }.getOrDefault(false)) return
            HangLedger.clear(AndroidKeyValueStore(app, STORE_NAME), AndroidKeyValueStore(app, SEEN_STORE_NAME))
        }

        /** True when a hang replayed this launch is the one the OS killed [pid] for at [exitMillis]. */
        fun replayedHangCovers(
            pid: Int,
            exitMillis: Long,
        ): Boolean = current?.replayedHangCovers(pid, exitMillis) ?: false
    }
}
