package io.base14.scout.ios

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.QuartzCore.CADisplayLink
import platform.darwin.NSObject

/**
 * Detects janky frames via a main-runloop `CADisplayLink`, inside the Kotlin engine so KMP
 * apps get `long_task`/`frozen_frame` from the single common init. Port of ScoutKit's
 * `FrameWatcher`: a frame interval past 100ms emits `long_task`; past 700ms, `frozen_frame`.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosFrameWatcher {
    private var displayLink: CADisplayLink? = null
    private val target = Ticker()

    fun start(longTaskMs: Double = 100.0, frozenMs: Double = 700.0) {
        if (displayLink != null) return
        target.longTaskMs = longTaskMs
        target.frozenMs = frozenMs
        val link = CADisplayLink.displayLinkWithTarget(target, platform.Foundation.NSSelectorFromString("scoutTick:"))
        link.addToRunLoop(NSRunLoop.mainRunLoop, forMode = NSRunLoopCommonModes)
        displayLink = link
    }

    fun stop() {
        displayLink?.invalidate()
        displayLink = null
        target.lastTimestamp = 0.0
    }

    /** The app went to the background (call on the main thread): the display link stops there. */
    fun pause() = target.pause()

    /** Back in the foreground (call on the main thread): the next frame starts the count again. */
    fun resume() = target.resume()

    internal class Ticker : NSObject() {
        var lastTimestamp: Double = 0.0
        var longTaskMs: Double = 100.0
        var frozenMs: Double = 700.0

        /** In the background, where the time between two frames is no frame at all. */
        private var paused: Boolean = false

        fun pause() {
            paused = true
        }

        fun resume() {
            paused = false
            lastTimestamp = 0.0
        }

        @kotlinx.cinterop.ObjCAction
        fun scoutTick(link: CADisplayLink) {
            judge(link.timestamp)?.let { (frameMs, frozen) ->
                if (frozen) ScoutEngine.reportFrozenFrame(frameMs) else ScoutEngine.reportLongTask(frameMs)
            }
        }

        /** The frame ending at [timestamp] (seconds): its length, and whether it froze, when it is slow. */
        internal fun judge(timestamp: Double): Pair<Long, Boolean>? {
            val previous = lastTimestamp
            lastTimestamp = timestamp
            // A frame the display link delivers before the foreground notification doesn't count either.
            if (previous == 0.0 || paused) return null
            val frameMs = (timestamp - previous) * 1000.0
            return when {
                frameMs >= frozenMs -> frameMs.toLong() to true
                frameMs >= longTaskMs -> frameMs.toLong() to false
                else -> null
            }
        }
    }
}
