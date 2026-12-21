package io.base14.scout.android.internal

import android.app.Application
import io.base14.scout.android.instrumentation.AnrInstrumentation
import io.base14.scout.android.instrumentation.CrashInstrumentation
import io.base14.scout.android.instrumentation.DynamicAttributes
import io.base14.scout.android.instrumentation.ExitInfoInstrumentation
import io.base14.scout.android.instrumentation.JankInstrumentation
import io.base14.scout.android.instrumentation.LifecycleInstrumentation
import io.base14.scout.android.instrumentation.NativeCrashHandler
import io.base14.scout.android.instrumentation.ScoutMetrics
import io.base14.scout.android.instrumentation.ScreenInstrumentation
import io.base14.scout.android.instrumentation.ScreenTracker
import io.base14.scout.android.instrumentation.StartupInstrumentation
import io.base14.scout.android.instrumentation.TapInstrumentation
import io.base14.scout.android.instrumentation.UncleanExitInstrumentation
import io.base14.scout.core.ScoutConfig
import io.base14.scout.core.ScoutCore

internal object ScoutInstrumentation {
    fun installAll(
        app: Application,
        core: ScoutCore,
        config: ScoutConfig,
        screenTracker: ScreenTracker,
    ) {
        if (config.enableLifecycleTracking) safe { LifecycleInstrumentation(core).install() }
        if (config.enableStartupTracking) safe { StartupInstrumentation(app, core).install() }
        if (config.enableScreenTracking) safe { ScreenInstrumentation(app, screenTracker).install() }
        if (config.enableCrashTracking) safe { CrashInstrumentation(core).install() }
        if (config.enableAnrTracking) {
            safe { anr = AnrInstrumentation(app, core).also { it.install() } }
        } else {
            safe { AnrInstrumentation.clearUnfinished(app) }
        }
        if (config.enableCrashTracking) safe { NativeCrashHandler(app, core).install() }
        if (config.enableCrashTracking) safe { UncleanExitInstrumentation(app, core).install() }
        if (config.enableJankTracking) safe { JankInstrumentation(app, core).install() }
        if (config.enableTapTracking) safe { TapInstrumentation(app, core).install() }
        if (config.enableMetrics) safe { ScoutMetrics(core).install() }
        safe { DynamicAttributes(app).install(core) }
    }

    @Volatile private var anr: AnrInstrumentation? = null

    /** The watchdog's hangs earlier processes didn't get out; after the crash replays. How many. */
    fun replayUnfinishedHangs(): Int = anr?.replayUnfinished() ?: 0

    /** How many reports it sent. */
    fun installExitInfoFallback(
        app: Application,
        core: ScoutCore,
        config: ScoutConfig,
        previousScreen: String? = null,
    ): Int {
        if (!config.enableCrashTracking) return 0
        return runCatching { ExitInfoInstrumentation(app, core, previousScreen).install() }.getOrDefault(0)
    }

    /** After [installExitInfoFallback] and the crash replays, so the deaths they reported are known. */
    fun reportUncleanExit(
        app: Application,
        core: ScoutCore,
        config: ScoutConfig,
    ) {
        if (config.enableCrashTracking) safe { UncleanExitInstrumentation(app, core).reportUncleanExit() }
    }

    private inline fun safe(block: () -> Unit) {
        runCatching { block() }
    }
}
