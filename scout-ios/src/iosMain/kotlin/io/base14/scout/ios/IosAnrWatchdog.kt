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
    private val pausedAtMs = AtomicLong(0)
    private val detector = HangDetector(thresholdMs)
    private val pollIntervalMs: Long = detector.pollIntervalMs
    private var mainThreadPort: platform.darwin.thread_t = 0u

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
        pausedAtMs.value = nowMs()
        paused.value = 1
    }

    /** Checks again from now (call on will-enter-foreground). */
    fun resume() {
        lastHeartbeatMs.value = nowMs()
        paused.value = 0
    }

    private fun loop() {
        var wasPaused = false
        while (running.value == 1) {
            if (paused.value == 1) {
                if (!wasPaused) {
                    wasPaused = true
                    detector.paused(pausedAtMs.value)?.let(::deliver)
                }
                usleep((pollIntervalMs * 1000).toUInt())
                continue
            }
            wasPaused = false
            dispatch_async(dispatch_get_main_queue()) {
                lastHeartbeatMs.value = nowMs()
            }
            val sleptFrom = nowMs()
            usleep((pollIntervalMs * 1000).toUInt())
            detector.check(sleptFrom, nowMs(), lastHeartbeatMs.value)?.let(::deliver)
        }
    }

    private fun deliver(event: HangDetector.Event) {
        when (event) {
            is HangDetector.Event.Started -> listener.started(event.elapsedMs, IosThreadBacktrace.capture(mainThreadPort))
            is HangDetector.Event.Continues -> listener.continues(event.elapsedMs)
            is HangDetector.Event.Ended -> listener.ended(event.durationMs)
        }
    }
}
