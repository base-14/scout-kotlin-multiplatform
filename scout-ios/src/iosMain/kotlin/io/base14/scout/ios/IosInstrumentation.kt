package io.base14.scout.ios

import io.base14.scout.core.ScoutCore
import io.base14.scout.core.platform.epochMillis
import io.base14.scout.core.platform.epochNanos
import io.base14.scout.core.platform.isoUtc
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIApplicationWillTerminateNotification
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

internal class IosInstrumentation(
    private val core: ScoutCore,
    private val processStartNanos: Long,
) {
    private var lastState: String = "inactive"
    private var anrWatchdog: IosAnrWatchdog? = null

    fun start() {
        if (core.config.enableStartupTracking) {
            emitStartup()
            observeWarmStarts()
        }
        if (core.config.enableAnrTracking) {
            anrWatchdog =
                IosAnrWatchdog(
                    core.config.anrThresholdMs,
                    object : IosAnrWatchdog.Listener {
                        override fun started(elapsedMs: Long, backtrace: IosThreadBacktrace.Backtrace) =
                            ScoutEngine.hangStarted(elapsedMs, backtrace.frames.joinToString("\n"), backtrace.binaryImagesJson)

                        override fun continues(elapsedMs: Long) = ScoutEngine.hangContinues(elapsedMs)

                        override fun ended(durationMs: Long) = ScoutEngine.hangEnded(durationMs)
                    },
                ).also { watchdog ->
                    watchdog.start()
                    val center = NSNotificationCenter.defaultCenter
                    val queue = NSOperationQueue.mainQueue
                    center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, queue) { _ -> watchdog.pause() }
                    center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, queue) { _ -> watchdog.resume() }
                }
        }
        if (core.config.enableTapTracking) {
            IosTapTracking.install()
        }
        if (core.config.enableHttpTracking) {
            IosHttpTracking.install()
        }
        if (core.config.enableJankTracking) {
            IosFrameWatcher.start(
                longTaskMs = core.config.longTaskThresholdMs.toDouble(),
                frozenMs = core.config.frozenFrameThresholdMs.toDouble(),
            )
            // The display link stops in the background: the first frame back would otherwise span
            // the whole time away and be reported as a frozen frame.
            val center = NSNotificationCenter.defaultCenter
            val queue = NSOperationQueue.mainQueue
            center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, queue) { _ -> IosFrameWatcher.pause() }
            center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, queue) { _ -> IosFrameWatcher.resume() }
        }
        if (core.config.enableScreenTracking) {
            IosScreenTracking.install()
        }
        IosMetricsCollector.start(
            memoryEnabled = core.config.enableMemoryMetrics,
            cpuEnabled = core.config.enableCpuMetrics,
            intervalSeconds = core.config.effectiveVitalsCollectionIntervalSeconds,
        )
        if (core.config.enableCrashTracking) observeForeground()
        if (core.config.enableLifecycleTracking) {
            val center = NSNotificationCenter.defaultCenter
            val queue = NSOperationQueue.mainQueue
            center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, queue) { _ ->
                core.sessionManager.onForeground()
                emitLifecycle("active")
            }
            center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, queue) { _ ->
                core.sessionManager.onBackground()
                emitLifecycle("background")
                core.forceFlush()
            }
        }
    }

    /**
     * Keeps the foreground marker behind `app_unclean_exit`: set while the app is active, cleared
     * when it resigns active (app switcher, so a swipe-kill there is not reported), goes to the
     * background or terminates cleanly. A launch straight into the background never sets it.
     */
    private fun observeForeground() {
        val center = NSNotificationCenter.defaultCenter
        val queue = NSOperationQueue.mainQueue
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, queue) { _ -> core.markForeground() }
        center.addObserverForName(UIApplicationWillResignActiveNotification, null, queue) { _ -> core.markBackground() }
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, queue) { _ -> core.markBackground() }
        center.addObserverForName(UIApplicationWillTerminateNotification, null, queue) { _ -> core.markBackground() }
        // Started after launch, when the app is already active.
        if (NSThread.isMainThread && UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive) {
            core.markForeground()
        }
    }

    /**
     * The cold start: from when the process started (the kernel's record of it, so time before
     * the SDK ran counts) until the app first becomes active. A launch that can't be timed that
     * way still gets its `app_startup`, as before, but no type or duration, so it stays out of the
     * cold start figures: iOS prewarmed the process, or the app first became active more than
     * [MAX_COLD_START_MS] after it started (it launched into the background), or the SDK started
     * when the app was already active. Scene-based apps report `.background` until their scene
     * connects, so the application state at SDK start can't tell a background launch.
     */
    private fun emitStartup() {
        val sdkStartedNanos = epochNanos()
        if (NSProcessInfo.processInfo.environment["ActivePrewarm"] == "1") {
            emitUntimedStartup(sdkStartedNanos)
            return
        }
        val start = processStartEpochNanos() ?: processStartNanos
        // Listening from now, so the first did-become-active isn't missed whatever thread this is.
        val center = NSNotificationCenter.defaultCenter
        var observer: platform.darwin.NSObjectProtocol? = null
        observer =
            center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ ->
                val o = observer ?: return@addObserverForName
                center.removeObserver(o)
                observer = null
                emitColdStartup(start, sdkStartedNanos)
            }
        // The application state is read on the main queue's next turn: off the main thread it
        // can't be read, and a SwiftUI app starts the SDK in App.init, before UIApplication
        // exists (the state then reads as active). Active by then, with no did-become-active
        // seen: the SDK started after the app became active (a consent-gated init, say). That
        // launch wasn't the SDK's to time; timing it would put the wait into the cold start figures.
        dispatch_async(dispatch_get_main_queue()) {
            val o = observer ?: return@dispatch_async
            if (UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive) {
                center.removeObserver(o)
                observer = null
                emitUntimedStartup(sdkStartedNanos)
            }
        }
    }

    /** Cold start from [start] until now, or the untimed span when that's too long to be one. */
    private fun emitColdStartup(start: Long, sdkStartedNanos: Long) {
        val end = epochNanos()
        val durMs = (end - start) / 1_000_000L
        if (durMs !in 0..MAX_COLD_START_MS) {
            emitUntimedStartup(sdkStartedNanos)
            return
        }
        core.addBreadcrumb("startup", "cold ${durMs}ms")
        core.emit(
            name = ScoutSpans.APP_STARTUP,
            attributes = startupAttributes("cold", durMs),
            startNanos = start,
            endNanos = end,
        )
    }

    /** `app_startup` as releases before cold/warm types sent it: up to SDK start, no type. */
    private fun emitUntimedStartup(sdkStartedNanos: Long) {
        val durMs = (sdkStartedNanos - processStartNanos) / 1_000_000L
        core.addBreadcrumb("startup", "cold ${durMs}ms")
        core.emit(
            name = ScoutSpans.APP_STARTUP,
            startNanos = processStartNanos,
            endNanos = sdkStartedNanos,
        )
    }

    private companion object {
        /** A launch that takes longer than this to become active wasn't a user-visible cold start. */
        const val MAX_COLD_START_MS = 30_000L
    }

    /**
     * A warm start: from the app heading back to the foreground until it is active again, as
     * scout-react measures it. Only after it was in the background: a scene-based app also enters
     * the foreground while it launches, and coming back from the app switcher isn't a start.
     */
    private fun observeWarmStarts() {
        val center = NSNotificationCenter.defaultCenter
        val queue = NSOperationQueue.mainQueue
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, queue) { _ ->
            wasInBackground = true
            enteringForegroundNanos = null
        }
        center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, queue) { _ ->
            if (wasInBackground) enteringForegroundNanos = epochNanos()
            wasInBackground = false
        }
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, queue) { _ ->
            val start = enteringForegroundNanos ?: return@addObserverForName
            enteringForegroundNanos = null
            val end = epochNanos()
            // Emitted once every observer of this notification has run, so after the session
            // manager's onForeground: a session that timed out in the background is replaced
            // first, and the warm start belongs to the new one.
            queue.addOperationWithBlock {
                core.emit(
                    name = ScoutSpans.APP_STARTUP,
                    attributes = startupAttributes("warm", (end - start) / 1_000_000L),
                    startNanos = start,
                    endNanos = end,
                )
            }
        }
    }

    private var enteringForegroundNanos: Long? = null
    private var wasInBackground = false

    private fun startupAttributes(type: String, durationMs: Long): Map<String, Any> =
        mapOf(
            ScoutAttributes.APP_STARTUP_TYPE to type,
            ScoutAttributes.APP_STARTUP_DURATION to (durationMs / 1000.0).toString(),
        )

    private fun emitLifecycle(state: String) {
        val previous = lastState
        lastState = state
        core.addBreadcrumb("lifecycle", state)
        core.emit(
            name = ScoutSpans.APP_LIFECYCLE_CHANGED,
            attributes = mapOf(
                ScoutAttributes.APP_LIFECYCLE_ID to randomUuidString(),
                ScoutAttributes.APP_LIFECYCLE_STATE to state,
                ScoutAttributes.APP_LIFECYCLE_PREVIOUS_STATE to previous,
                ScoutAttributes.APP_LIFECYCLE_TIMESTAMP to isoUtc(epochMillis()),
            ),
        )
    }
}
