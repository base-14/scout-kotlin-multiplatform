package io.base14.scout.ios

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSProcessInfo
import platform.darwin.DISPATCH_QUEUE_PRIORITY_HIGH
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.posix.usleep
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong

/**
 * Main-thread hang / ANR watchdog living inside the Kotlin engine, so KMP apps get ANR
 * detection from the single common `Scout.initialize` call (no Swift layer required).
 * A background queue posts a heartbeat onto the main queue every poll interval; if the
 * main thread doesn't service it within the threshold, the hung main thread's stack is taken
 * then ([Listener.started]), and the hang is reported when the main thread answers again
 * ([Listener.ended]), with its whole length. Mirrors ScoutKit's `AppHangWatchdog`.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosAnrWatchdog(
    private val thresholdMs: Long,
    private val listener: Listener,
) {
    interface Listener {
        fun started(elapsedMs: Long, backtrace: IosThreadBacktrace.Backtrace)

        fun continues(elapsedMs: Long)

        fun ended(durationMs: Long)
    }

    private val running = AtomicInt(0)
    private val paused = AtomicInt(0)
    private val lastHeartbeatMs = AtomicLong(0)
    private val inHang = AtomicInt(0)
    private val pollIntervalMs: Long = maxOf(200L, thresholdMs / 5)

    /** How much later than asked a sleep may end before this thread counts as stalled. */
    private val stallSlackMs: Long = minOf(1_000L, thresholdMs - 2 * pollIntervalMs).coerceAtLeast(pollIntervalMs / 2)
    private var pausedAtMs: Long = 0
    private var mainThreadPort: platform.darwin.thread_t = 0u
    private var hangStartMs: Long = 0

    /** After a sleep that overran: when this thread ran again, and until when to hold off. */
    private var stalledAtMs: Long = 0
    private var graceUntilMs: Long = 0

    private fun nowMs(): Long = (NSProcessInfo.processInfo.systemUptime * 1000.0).toLong()

    fun start() {
        if (!running.compareAndSet(0, 1)) return
        mainThreadPort = IosThreadBacktrace.currentPort()
        lastHeartbeatMs.value = nowMs()
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_HIGH.toLong(), 0u)) {
            loop()
        }
    }

    fun stop() {
        running.value = 0
    }

    /**
     * Stops checking while the app is in the background (call on did-enter-background): iOS
     * suspends it there, and the time it spends suspended is no hang.
     */
    fun pause() {
        pausedAtMs = nowMs()
        paused.value = 1
    }

    /** Checks again from now (call on will-enter-foreground). */
    fun resume() {
        lastHeartbeatMs.value = nowMs()
        graceUntilMs = 0
        paused.value = 0
    }

    private fun loop() {
        while (running.value == 1) {
            if (paused.value == 1) {
                // Paused on the main thread, so a hang this watchdog saw had ended by then.
                if (inHang.compareAndSet(1, 0)) listener.ended(pausedAtMs - hangStartMs)
                usleep((pollIntervalMs * 1000).toUInt())
                continue
            }
            dispatch_async(dispatch_get_main_queue()) {
                lastHeartbeatMs.value = nowMs()
            }
            val sleptFrom = nowMs()
            usleep((pollIntervalMs * 1000).toUInt())
            val now = nowMs()
            if (now - sleptFrom > pollIntervalMs * 2 + stallSlackMs) {
                // This thread didn't run either (the process was suspended or stopped, or the CPU
                // starved it), so the main thread may simply not have had a turn: give it one
                // threshold's time to answer before judging.
                stalledAtMs = now
                graceUntilMs = now + thresholdMs
            }
            val heartbeat = lastHeartbeatMs.value
            // Still waiting for the main thread's first answer since the stall. If it doesn't
            // answer within the grace period, the raw time since its last answer is judged.
            if (now < graceUntilMs && heartbeat < stalledAtMs) continue
            val elapsedMs = now - heartbeat
            if (elapsedMs >= thresholdMs) {
                if (inHang.compareAndSet(0, 1)) {
                    // Not before the stall: the main thread may have had no turn during it.
                    hangStartMs = maxOf(heartbeat, stalledAtMs)
                    listener.started(now - hangStartMs, IosThreadBacktrace.capture(mainThreadPort))
                } else {
                    listener.continues(now - hangStartMs)
                }
            } else if (inHang.compareAndSet(1, 0)) {
                // The heartbeats queued during the hang ran as soon as it ended.
                listener.ended(heartbeat - hangStartMs)
            }
        }
    }
}
