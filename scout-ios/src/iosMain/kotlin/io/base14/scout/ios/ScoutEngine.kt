package io.base14.scout.ios

import io.base14.scout.core.PendingEnabled
import io.base14.scout.core.ReportIds
import io.base14.scout.core.ScoutConfig
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.bridge.BridgeCodec
import io.base14.scout.core.export.ScoutLogLevel
import io.base14.scout.core.platform.epochMillis
import io.base14.scout.core.platform.epochNanos
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import kotlin.concurrent.Volatile

/**
 * The Kotlin/Native bridge that the Swift `ScoutKit` layer drives. It owns the shared engine
 * (`ScoutCore`) and exposes the entry points Swift auto-instrumentation calls into: screen
 * changes (UIViewController swizzling), HTTP (URLProtocol), and native-crash ingest. Lifecycle
 * and startup are captured here in Kotlin/Native via NSNotificationCenter.
 */
object ScoutEngine {
    private val processStartNanos = epochNanos()
    private var core: ScoutCore? = null
    private var instrumentation: IosInstrumentation? = null

    /** A [setEnabled] call made before [initialize]; it wins over `ScoutConfig.enabled`. */
    private val pendingEnabled = PendingEnabled()

    @Volatile private var pendingBeforeSend: ((String, MutableMap<String, Any>) -> Boolean)? = null

    /**
     * The `ScoutConfig.beforeSend` filter for the next [configure]. Its own
     * call rather than a `configure` parameter, so existing callers of that
     * full argument list keep compiling. Call it before [configure] (or
     * `Scout.start`); it has no effect once initialized. `Scout.start` with a
     * `beforeSend:` replaces it.
     */
    fun setBeforeSend(beforeSend: ((String, MutableMap<String, Any>) -> Boolean)?) {
        if (core != null) {
            if (core?.config?.debugLogging == true) println("SCOUTDBG setBeforeSend after initialize: ignored")
            return
        }
        pendingBeforeSend = beforeSend
    }

    @Volatile private var emitAppCrashSibling: Boolean = true

    /**
     * Whether each KSCrash crash is also sent as an `app_crash` (marked `crash.legacy_sibling` =
     * "true") next to its `native_crash`, as releases before 0.1.15 did, so filters and dashboards
     * keyed on `app_crash` keep working; the RUM crash view counts the native_crash only. On by
     * default. Kept off ScoutConfig so that class's signature stays as released. Call before
     * [configure] to cover reports from the previous run.
     */
    fun setEmitIosAppCrashSibling(value: Boolean) {
        emitAppCrashSibling = value
    }

    internal fun emitsAppCrashSibling(): Boolean = emitAppCrashSibling

    // The collector endpoint, exposed so HTTP instrumentation can skip the SDK's own
    // telemetry uploads (otherwise every export is captured as a new http.request → loop).
    var collectorEndpoint: String = ""
        private set

    internal fun ignoreUrlPatterns(): List<String> = core?.config?.ignoreUrlPatterns ?: emptyList()

    fun configure(
        serviceName: String,
        endpoint: String,
        environment: String?,
        headers: Map<String, String>,
        sessionSampleRate: Double,
    ) {
        configure(serviceName, endpoint, environment, headers, sessionSampleRate, true, true, true)
    }

    @Suppress("LongParameterList")
    fun configure(
        serviceName: String,
        endpoint: String,
        environment: String?,
        headers: Map<String, String>,
        sessionSampleRate: Double,
        enableScreenTracking: Boolean,
        enableTapTracking: Boolean,
        enableStartupTracking: Boolean,
        resourceAttributes: Map<String, String> = emptyMap(),
        enableMemoryMetrics: Boolean = false,
        enableCpuMetrics: Boolean = false,
        enableFrameMetrics: Boolean = false,
        exportIntervalSeconds: Int = 30,
        maxExportBatchSize: Int = 512,
        maxQueueSize: Int = 2048,
        maxRetries: Int = 0,
        vitalsCollectionIntervalSeconds: Int = 60,
        offlineBufferEnabled: Boolean = false,
        metricExportIntervalSeconds: Int = -1,
        enableAnrTracking: Boolean = true,
        anrThresholdMs: Long = 5_000,
        enableCrashTracking: Boolean = true,
        serviceVersion: String? = null,
        alwaysCaptureErrors: Boolean = true,
        sessionTimeoutMinutes: Int = 30,
        maxSessionDurationMinutes: Int = 60,
        firstPartyHosts: List<String> = emptyList(),
        ignoreUrlPatterns: List<String> = emptyList(),
        enableHttpTracking: Boolean = true,
        enableErrorTracking: Boolean = true,
        enableJankTracking: Boolean = true,
        enableLifecycleTracking: Boolean = true,
        enableLogging: Boolean = true,
        enableMetrics: Boolean = true,
        longTaskThresholdMs: Long = 100,
        frozenFrameThresholdMs: Long = 700,
        maxOfflineStorageMb: Int = 5,
        debugLogging: Boolean = false,
        userSampling: Boolean? = null,
        enabled: Boolean = true,
    ) {
        initialize(
            ScoutConfig(
                serviceName = serviceName,
                endpoint = endpoint,
                serviceVersion = serviceVersion,
                environment = environment,
                headers = headers,
                resourceAttributes = resourceAttributes,
                sessionSampleRate = sessionSampleRate,
                alwaysCaptureErrors = alwaysCaptureErrors,
                sessionTimeoutMinutes = sessionTimeoutMinutes,
                maxSessionDurationMinutes = maxSessionDurationMinutes,
                firstPartyHosts = firstPartyHosts,
                ignoreUrlPatterns = ignoreUrlPatterns,
                enableScreenTracking = enableScreenTracking,
                enableTapTracking = enableTapTracking,
                enableHttpTracking = enableHttpTracking,
                enableErrorTracking = enableErrorTracking,
                enableCrashTracking = enableCrashTracking,
                enableAnrTracking = enableAnrTracking,
                enableJankTracking = enableJankTracking,
                enableLifecycleTracking = enableLifecycleTracking,
                enableStartupTracking = enableStartupTracking,
                enableLogging = enableLogging,
                enableMetrics = enableMetrics,
                enableMemoryMetrics = enableMemoryMetrics,
                enableCpuMetrics = enableCpuMetrics,
                enableFrameMetrics = enableFrameMetrics,
                exportIntervalSeconds = exportIntervalSeconds,
                maxExportBatchSize = maxExportBatchSize,
                maxQueueSize = maxQueueSize,
                maxRetries = maxRetries,
                metricExportIntervalSeconds = metricExportIntervalSeconds.takeIf { it > 0 },
                vitalsCollectionIntervalSeconds = vitalsCollectionIntervalSeconds,
                offlineBufferEnabled = offlineBufferEnabled,
                anrThresholdMs = anrThresholdMs,
                longTaskThresholdMs = longTaskThresholdMs,
                frozenFrameThresholdMs = frozenFrameThresholdMs,
                maxOfflineStorageMb = maxOfflineStorageMb,
                debugLogging = debugLogging,
                userSampling = userSampling,
                enabled = enabled,
            ),
        )
    }

    fun initialize(config: ScoutConfig) {
        if (core != null) return
        val effective = pendingEnabled.applyTo(config).let { c ->
            pendingBeforeSend?.let { c.copy(beforeSend = it) } ?: c
        }
        if (effective.enableCrashTracking) IosCrashReporter.install()
        collectorEndpoint = effective.endpoint
        val created = ScoutCore(
            config = effective,
            store = IosKeyValueStore(),
            httpClient = HttpClient(Darwin),
            platformResourceAttributes = iosResourceAttributes(),
            cacheDirPath = null,
            clock = { epochMillis() },
            processFacts = iosProcessFacts(),
            markerStore = IosKeyValueStore(),
        )
        core = created
        IosDynamicAttributes.enableMonitoring()
        created.dynamicAttributesProvider = {
            val m = IosDynamicAttributes.collect().toMutableMap()
            currentScreenName?.let { m[ScoutAttributes.SCREEN_NAME] = it }
            m
        }
        // Taken before the watchdog starts, which saves the next one under the same key.
        val unfinishedHangs = runCatching { takeUnfinishedHangs() }.getOrDefault(emptyList())
        instrumentation = IosInstrumentation(created, processStartNanos).also { it.start() }
        // Before the unclean-exit check and MetricKit (below), which must know these hangs.
        if (unfinishedHangs.isNotEmpty()) created.runWhenEnabled { runCatching { reportUnfinishedHangs(unfinishedHangs) } }
        // Reports from an earlier enabled run wait for an enabled point when this launch starts disabled.
        if (effective.enableCrashTracking) {
            created.runWhenEnabled {
                runCatching { IosCrashReporter.drainPending() }
                // After the drain, so a death KSCrash just reported isn't reported again.
                runCatching { created.takeUncleanExit()?.let { created.emitUncleanExit(it) } }
                // After the drain, so MetricKit copies of the crashes it just reported are recognised.
                runCatching { IosMetricKitSubscriber.start() }
            }
        }
    }

    /**
     * Runtime kill switch. `false` flushes what was already recorded, ends the
     * session and then drops everything (errors and crashes included). `true`
     * starts a fresh session. Repeating the current value is a no-op. Not
     * persisted. A call before [initialize] is held and wins over the config.
     */
    fun setEnabled(value: Boolean) {
        val c = core
        if (c == null) pendingEnabled.hold(value) else c.setEnabled(value)
    }

    /** Whether RUM is collecting. False before [initialize]. */
    val isEnabled: Boolean get() = core?.isEnabled ?: false

    internal fun crashReportOccurredWhileDisabled(rawTimestamp: String?): Boolean =
        core?.crashReportOccurredWhileDisabled(rawTimestamp) ?: false

    internal fun occurredWhileDisabled(epochMillis: Long): Boolean = core?.occurredWhileDisabled(epochMillis) ?: false

    internal fun recordInProcessCrash(rawTimestamp: String?, buildVersion: String?, signal: Int?) {
        core?.recordInProcessCrash(rawTimestamp, buildVersion, signal)
    }

    internal fun absorbMetricKitCopy(
        windowBegin: Long,
        windowEnd: Long,
        buildVersion: String?,
        signal: Int?,
        terminationReason: String?,
    ): Boolean = core?.absorbMetricKitCopy(windowBegin, windowEnd, buildVersion, signal, terminationReason) ?: false

    internal fun metricKitSessionAttrs(windowBegin: Long, windowEnd: Long): Map<String, Any> =
        core?.metricKitSessionAttrs(windowBegin, windowEnd) ?: emptyMap()

    internal fun crashTimeSessionAttrs(rawTimestamp: String?): Map<String, Any> =
        core?.crashTimeSessionAttrs(rawTimestamp) ?: emptyMap()

    /** Sends what was recorded now, off the calling (main) thread. */
    internal fun flushNow() {
        val c = core ?: return
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { c.forceFlush() }
    }

    /** The screen the previous run was on when it ended (the one a crash report comes from). */
    internal fun lastPersistedScreenName(): String? = core?.lastPersistedScreenName()

    /** The previous run's breadcrumbs and screen, as a crash report of it carries them. */
    private fun previousRunAttrs(): Map<String, String> =
        buildMap {
            put(ScoutAttributes.BREADCRUMBS, previousBreadcrumbsJson())
            core?.lastPersistedScreenName()?.let { put(ScoutAttributes.SCREEN_NAME, it) }
        }

    private fun contextAttrs(context: Map<String, String>): Map<String, String> =
        context.filterKeys { it == ScoutAttributes.BREADCRUMBS || it == ScoutAttributes.SCREEN_NAME }

    /**
     * The previous run's breadcrumbs and screen for the saved crash report [id], as when it was
     * first sent: a later launch that sends it again (see [replaySavedCrash]) has another run
     * before it. Also under crash.last_screen.
     */
    internal fun crashReplayContext(id: String): Map<String, String> {
        val c = core ?: return emptyMap()
        return c.replayContext(id) {
            val attrs = previousRunAttrs()
            attrs + listOfNotNull(attrs[ScoutAttributes.SCREEN_NAME]?.let { ScoutAttributes.CRASH_LAST_SCREEN to it })
        }
    }

    internal fun forgetCrashReplayContext(id: String) {
        core?.forgetReplayContext(id)
    }

    /** [ScoutCore.replaySaved]: [delete] runs once the export succeeds. True when sent. */
    internal fun replaySavedCrash(emit: () -> Unit, delete: () -> Unit): Boolean {
        val c = core ?: return false
        return c.replaySaved(emit, delete)
    }

    private var currentScreenSpan: ScoutCore.ScoutSpan? = null
    private var currentScreenName: String? = null
    private var screenEnterNanos: Long = 0
    private var lastTapNanos: Long? = null
    private var fbcEmitted: Boolean = false

    // Live breadcrumb trail for the current session; previous-session trail (survives a crash).
    private fun breadcrumbsJson(): String = core?.breadcrumbs?.toJson() ?: "[]"
    private fun previousBreadcrumbsJson(): String = core?.breadcrumbs?.previousSessionJson ?: "[]"

    fun setScreen(name: String) {
        val c = core ?: return
        val previous = currentScreenName
        val nowNanos = epochNanos()
        if (c.config.enableScreenTracking) {
            if (previous != null) {
                val timeSpentMs = (nowNanos - screenEnterNanos) / 1_000_000L
                c.emit(
                    ScoutSpans.VIEW_SESSION,
                    mapOf(
                        ScoutAttributes.SCREEN_NAME to previous,
                        ScoutAttributes.VIEW_TIME_SPENT to (timeSpentMs / 1000.0).toString(),
                    ),
                )
            }
            if (!fbcEmitted) {
                fbcEmitted = true
                val fbcMs = (nowNanos - processStartNanos) / 1_000_000L
                c.emit(
                    ScoutSpans.APP_VITAL,
                    mapOf(
                        ScoutAttributes.VITAL_NAME to "fbc",
                        ScoutAttributes.VITAL_TYPE to "startup",
                        ScoutAttributes.VITAL_DURATION to (fbcMs / 1000.0).toString(),
                        ScoutAttributes.VITAL_DURATION_MS to fbcMs,
                    ),
                )
            }
            val tapNanos = lastTapNanos
            if (previous != null && tapNanos != null && (nowNanos - tapNanos) in 0..5_000_000_000L) {
                val invMs = (nowNanos - tapNanos) / 1_000_000L
                c.emit(
                    ScoutSpans.APP_VITAL,
                    mapOf(
                        ScoutAttributes.VITAL_NAME to "inv",
                        ScoutAttributes.VITAL_TYPE to "navigation",
                        ScoutAttributes.VITAL_DURATION to (invMs / 1000.0).toString(),
                        ScoutAttributes.VITAL_DURATION_MS to invMs,
                        ScoutAttributes.VITAL_FROM_SCREEN to previous,
                        ScoutAttributes.VITAL_TO_SCREEN to name,
                    ),
                )
            }
            currentScreenSpan?.end()
            val attrs = LinkedHashMap<String, Any>()
            attrs[ScoutAttributes.SCREEN_NAME] = name
            attrs[ScoutAttributes.VIEW_ID] = randomUuidString()
            attrs[ScoutAttributes.VIEW_LOADING_TYPE] = if (previous == null) "initial_load" else "route_change"
            attrs[ScoutAttributes.VIEW_IS_ACTIVE] = true
            previous?.let { attrs[ScoutAttributes.VIEW_REFERRER] = it }
            currentScreenSpan = c.beginScreen(name = ScoutSpans.SCREEN_VIEW, attributes = attrs)
        }
        lastTapNanos = null
        screenEnterNanos = nowNanos
        currentScreenName = name
        c.addBreadcrumb("navigation", name)
    }

    fun reportHttp(
        method: String,
        url: String,
        statusCode: Long,
        responseSize: Long,
        errorMessage: String?,
        startEpochNanos: Long,
        endEpochNanos: Long,
    ) {
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.HTTP_METHOD] = method
        attrs[ScoutAttributes.URL_FULL] = url
        attrs[ScoutAttributes.HTTP_STATUS_CODE] = statusCode.toString()
        attrs[ScoutAttributes.HTTP_BODY_SIZE] = (if (responseSize < 0) 0 else responseSize).toString()
        attrs[ScoutAttributes.HTTP_DURATION_MS] = ((endEpochNanos - startEpochNanos) / 1_000_000L).toString()
        attrs[ScoutAttributes.HTTP_ROUTE] = routeOf(url)
        errorMessage?.takeIf { it.isNotEmpty() }?.let { attrs[ScoutAttributes.HTTP_ERROR] = it }
        core?.emit(
            name = ScoutSpans.HTTP_REQUEST,
            attributes = attrs,
            startNanos = startEpochNanos,
            endNanos = endEpochNanos,
            errorMessage = errorMessage?.takeIf { it.isNotEmpty() },
            isClient = true,
        )
        core?.addBreadcrumb("http", "$method $url")
    }

    private fun routeOf(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        val path = afterScheme.substringAfter("/", "").substringBefore("?").substringBefore("#")
        return if (path.isEmpty()) "/" else "/$path"
    }

    fun beginHttp(method: String, url: String, startNanos: Long): ScoutCore.ScoutSpan? =
        core?.beginSpan(
            name = ScoutSpans.HTTP_REQUEST,
            attributes = mapOf(ScoutAttributes.HTTP_METHOD to method, ScoutAttributes.URL_FULL to url),
            startNanos = startNanos,
            isClient = true,
        )

    fun endHttp(
        span: ScoutCore.ScoutSpan,
        method: String,
        url: String,
        statusCode: Long,
        responseSize: Long,
        errorMessage: String?,
        startEpochNanos: Long,
        endEpochNanos: Long,
    ) {
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.HTTP_STATUS_CODE] = statusCode.toString()
        attrs[ScoutAttributes.HTTP_BODY_SIZE] = (if (responseSize < 0) 0 else responseSize).toString()
        attrs[ScoutAttributes.HTTP_DURATION_MS] = ((endEpochNanos - startEpochNanos) / 1_000_000L).toString()
        attrs[ScoutAttributes.HTTP_ROUTE] = routeOf(url)
        errorMessage?.takeIf { it.isNotEmpty() }?.let { attrs[ScoutAttributes.HTTP_ERROR] = it }
        span.end(endNanos = endEpochNanos, attributes = attrs, errorMessage = errorMessage?.takeIf { it.isNotEmpty() })
        core?.addBreadcrumb("http", "$method $url")
    }

    fun firstPartyTraceparent(host: String?, span: ScoutCore.ScoutSpan): String? {
        if (host == null) return null
        val hosts = core?.config?.firstPartyHosts ?: return null
        val match = hosts.any { pattern ->
            if (pattern.startsWith("*.")) {
                host == pattern.substring(2) || host.endsWith(pattern.substring(1))
            } else {
                host == pattern
            }
        }
        return if (match) span.traceparent else null
    }

    fun reportNativeCrash(attributes: Map<String, String>) = reportNativeCrash(attributes, emptyMap(), null)

    /**
     * [sessionAttrs] place the crash in the session it happened in (and say so), [startNanos] at
     * the time it happened when that is known only now. [context] is what the process before
     * this one left ([crashReplayContext]); without it, read now.
     */
    internal fun reportNativeCrash(
        attributes: Map<String, String>,
        sessionAttrs: Map<String, Any>,
        startNanos: Long?,
        context: Map<String, String>? = null,
    ) {
        val attrs = LinkedHashMap<String, Any>(attributes)
        // The crash killed the previous session, so use that session's persisted breadcrumb trail.
        attrs.putAll(context?.let(::contextAttrs) ?: previousRunAttrs())
        attrs.putAll(sessionAttrs)
        val start = startNanos ?: epochNanos()
        core?.emit(
            name = ScoutSpans.NATIVE_CRASH,
            attributes = attrs,
            startNanos = start,
            endNanos = start,
            errorMessage = attributes[ScoutAttributes.ERROR_MESSAGE] ?: "native crash",
        )
    }

    /** The app_crash sibling of a KSCrash report, as releases before 0.1.15 sent it (kept for their filters). */
    @Deprecated("Crashes are reported as native_crash; app_crash is the KSCrash report's legacy sibling.")
    fun reportAppCrash(attributes: Map<String, String>) = emitAppCrashSibling(attributes)

    internal fun emitAppCrashSibling(attributes: Map<String, String>, context: Map<String, String>? = null) {
        val attrs = LinkedHashMap<String, Any>(attributes)
        attrs[ScoutAttributes.ERROR_ID] = randomUuidString()
        attrs[ScoutAttributes.ERROR_HANDLED] = "false"
        attrs[ScoutAttributes.ERROR_HANDLING] = "unhandled"
        attrs[ScoutAttributes.ERROR_SOURCE_TYPE] = "ios"
        attrs.putAll(context?.let(::contextAttrs) ?: previousRunAttrs())
        core?.emit(
            name = ScoutSpans.APP_CRASH,
            attributes = attrs,
            errorMessage = attributes[ScoutAttributes.ERROR_MESSAGE] ?: "app crash",
        )
    }

    private val hangStore = IosKeyValueStore()
    private val hangLock = platform.Foundation.NSLock()
    private var pendingHang: PendingHang? = null

    /**
     * SDK-internal: called by the SDK's own hang watchdogs (ScoutKit's `AppHangWatchdog` and the
     * engine's), not by apps. The watchdog saw the main thread hung for [elapsedMs], past its
     * threshold. The hang is reported when it ends ([hangEnded]), with its whole length; saved
     * until then so that a hang the app doesn't survive is reported on a later launch.
     */
    fun hangStarted(elapsedMs: Long, mainThreadStack: String, binaryImagesJson: String?) {
        val c = core ?: return
        c.addBreadcrumb("anr", "App not responding: ${elapsedMs}ms")
        val now = epochMillis()
        val hang =
            PendingHang(
                startMillis = now - elapsedMs,
                lastSeenMillis = now,
                stack = mainThreadStack,
                binaryImagesJson = binaryImagesJson?.takeIf { it.isNotEmpty() },
                screenName = currentScreenName,
                pid = platform.posix.getpid(),
                detectionMs = elapsedMs,
            )
        hangLock.lock()
        try {
            pendingHang = hang
            hangStore.putStringDurable(PendingHang.STORE_KEY, hang.encode())
        } finally {
            hangLock.unlock()
        }
    }

    /** SDK-internal (see [hangStarted]): the hang has lasted [elapsedMs] so far. */
    fun hangContinues(elapsedMs: Long) {
        hangLock.lock()
        try {
            val hang = pendingHang ?: return
            val seen = hang.copy(lastSeenMillis = maxOf(hang.lastSeenMillis, hang.startMillis + elapsedMs))
            pendingHang = seen
            hangStore.putString(PendingHang.SEEN_KEY, seen.seenValue())
        } finally {
            hangLock.unlock()
        }
    }

    /** SDK-internal (see [hangStarted]): the main thread answered again after [durationMs]. */
    fun hangEnded(durationMs: Long) {
        val c = core ?: return
        val hang: PendingHang
        val ended: PendingHang
        hangLock.lock()
        try {
            hang = pendingHang ?: return
            pendingHang = null
            ended = hang.copy(lastSeenMillis = hang.startMillis + maxOf(durationMs, hang.durationMs), recovered = true)
            // Kept, marked recovered, until its report is out: a process that dies first leaves
            // it to the next launch.
            val kept = PendingHang.decodeList(hangStore.getString(PendingHang.PREVIOUS_KEY)) + ended
            hangStore.putStringDurable(PendingHang.PREVIOUS_KEY, PendingHang.encodeList(kept))
            hangStore.remove(PendingHang.SEEN_KEY)
            hangStore.removeDurable(PendingHang.STORE_KEY)
        } finally {
            hangLock.unlock()
        }
        c.replaySaved(
            emit = { emitWatchdogHang(ended, nextLaunch = false, sessionAttrs = emptyMap(), breadcrumbs = breadcrumbsJson()) },
            delete = { forgetHang(ended) },
        )
        // Over: a later death of this process is not this hang's.
        c.markInProcessHangRecovered()
    }

    /** [hang] was reported (or never will be): no later launch reports it. */
    private fun forgetHang(hang: PendingHang) {
        hangLock.lock()
        try {
            val kept = PendingHang.decodeList(hangStore.getString(PendingHang.PREVIOUS_KEY))
            val rest = kept.filterNot { it.pid == hang.pid && it.startMillis == hang.startMillis }
            if (rest.size == kept.size) return
            if (rest.isEmpty()) {
                hangStore.removeDurable(PendingHang.PREVIOUS_KEY)
            } else {
                hangStore.putStringDurable(PendingHang.PREVIOUS_KEY, PendingHang.encodeList(rest))
            }
        } finally {
            hangLock.unlock()
        }
        core?.forgetReplayContext(hangReportId(hang))
    }

    private fun hangReportId(hang: PendingHang): String =
        ReportIds.of("anr", core?.identity?.anonymousId ?: "", hang.pid?.toString() ?: "", hang.startMillis.toString())

    /**
     * Moves the hang the previous run was in when it ended to the hangs still to report, before
     * this run's watchdog saves its own under the same key, and returns all of those.
     */
    private fun takeUnfinishedHangs(): List<PendingHang> {
        val earlier = PendingHang.decodeList(hangStore.getString(PendingHang.PREVIOUS_KEY))
        val last =
            PendingHang.decode(hangStore.getString(PendingHang.STORE_KEY))
                ?.withSeen(hangStore.getString(PendingHang.SEEN_KEY))
                ?: return earlier
        val all = earlier + last
        hangStore.putStringDurable(PendingHang.PREVIOUS_KEY, PendingHang.encodeList(all))
        hangStore.remove(PendingHang.SEEN_KEY)
        hangStore.removeDurable(PendingHang.STORE_KEY)
        return all
    }

    /**
     * Hangs earlier runs didn't get out: each reported in the session it happened in, and kept
     * until its report is exported, so a launch that dies first leaves it to the next (which
     * sends it under the same anr.report_id).
     */
    private fun reportUnfinishedHangs(hangs: List<PendingHang>) {
        val c = core ?: return
        for (hang in hangs) {
            if (occurredWhileDisabled(hang.startMillis)) {
                forgetHang(hang)
                continue
            }
            // A hang the process died in explains its death: no app_unclean_exit for it as well.
            // Here, before the unclean-exit check, as the record flushAfterInProcessAnr keeps
            // comes later. One that ended doesn't.
            if (!hang.recovered) c.noteDeathReported(hang.lastSeenMillis)
            // The breadcrumbs of the run before the first launch that sent it.
            val breadcrumbs =
                c.replayContext(hangReportId(hang)) { mapOf(ScoutAttributes.BREADCRUMBS to previousBreadcrumbsJson()) }[ScoutAttributes.BREADCRUMBS]
                    ?: previousBreadcrumbsJson()
            c.replaySaved(
                emit = { emitWatchdogHang(hang, nextLaunch = true, sessionAttrs = c.sessionAttrsAt(hang.startMillis), breadcrumbs = breadcrumbs) },
                delete = { forgetHang(hang) },
            )
        }
    }

    private fun emitWatchdogHang(
        hang: PendingHang,
        nextLaunch: Boolean,
        sessionAttrs: Map<String, Any>,
        breadcrumbs: String,
    ) {
        val c = core ?: return
        val attrs = anrAttributes(hang.durationMs, hang.stack, "watchdog")
        hang.binaryImagesJson?.let { attrs[ScoutAttributes.ANR_BINARY_IMAGES_JSON] = it }
        // Named as scout-react sends them. Not recovered: the app ended while hung, and the
        // duration runs to when it was last seen hung; sent on a later launch. A hang that ended
        // but whose report wasn't out before the app ended is sent on a later launch, recovered.
        attrs["anr.recovered"] = (!nextLaunch || hang.recovered).toString()
        if (nextLaunch) attrs["anr.delivery"] = "next_launch"
        // The same on every launch that sends this hang.
        attrs["anr.report_id"] = hangReportId(hang)
        hang.detectionMs?.let { attrs["anr.detection_ms"] = it }
        attrs[ScoutAttributes.BREADCRUMBS] = breadcrumbs
        hang.screenName?.let { attrs[ScoutAttributes.SCREEN_NAME] = it }
        attrs.putAll(sessionAttrs)
        val start = hang.startMillis * 1_000_000L
        c.emit(
            name = ScoutSpans.ANR,
            attributes = attrs,
            startNanos = start,
            endNanos = start + hang.durationMs * 1_000_000L,
            errorMessage = "Application Not Responding",
        )
        // So MetricKit's report of this hang, a launch or more later, isn't counted again. The
        // hang began up to one poll before the watchdog's start time, which MetricKit doesn't count.
        val pollMs = HangDetector.pollIntervalMs(c.config.anrThresholdMs)
        c.flushAfterInProcessAnr(hang.startMillis, maxOf(0L, hang.durationMs - pollMs), hang.pid)
    }

    /**
     * A hang the in-process watchdog saw, reported at once with the time it had lasted so far.
     * The watchdogs in this SDK use [hangStarted] and [hangEnded], which report its whole length.
     */
    fun reportAnr(durationMs: Long, mainThreadStack: String) = reportAnr(durationMs, mainThreadStack, null)

    /**
     * A hang the in-process watchdog saw. [binaryImagesJson] lists the images the stack's frames
     * fall in (uuid, load address, path), so the stack can be symbolicated against dSYMs.
     */
    fun reportAnr(durationMs: Long, mainThreadStack: String, binaryImagesJson: String?) {
        val c = core ?: return
        c.addBreadcrumb("anr", "App not responding: ${durationMs}ms")
        val attrs = anrAttributes(durationMs, mainThreadStack, "watchdog")
        binaryImagesJson?.takeIf { it.isNotEmpty() }?.let { attrs[ScoutAttributes.ANR_BINARY_IMAGES_JSON] = it }
        attrs[ScoutAttributes.BREADCRUMBS] = breadcrumbsJson()
        currentScreenName?.let { attrs[ScoutAttributes.SCREEN_NAME] = it }
        c.emit(
            name = ScoutSpans.ANR,
            attributes = attrs,
            errorMessage = "Application Not Responding",
        )
        // So MetricKit's report of this hang, a launch or more later, isn't counted again.
        c.flushAfterInProcessAnr(epochMillis() - durationMs, durationMs)
    }

    /**
     * A MetricKit hang diagnostic, delivered a launch or more later. Dropped when the watchdog
     * already reported it; otherwise placed in the session and at the time it happened, as far as
     * the payload window tells. Carries MetricKit's call stack tree JSON as its stack.
     */
    internal fun reportMetricKitHang(durationMs: Long, callStackTreeJson: String, windowBegin: Long, windowEnd: Long) {
        val c = core ?: return
        if (c.absorbMetricKitHang(windowBegin, windowEnd, durationMs)) return
        val attrs = anrAttributes(durationMs, callStackTreeJson, "metric_kit")
        attrs["anr.timestamp_source"] = "metric_kit_payload_begin"
        attrs.putAll(c.metricKitSessionAttrs(windowBegin, windowEnd))
        val start = windowBegin * 1_000_000L
        c.emit(
            name = ScoutSpans.ANR,
            attributes = attrs,
            startNanos = start,
            endNanos = start + durationMs * 1_000_000L,
            errorMessage = "Application Not Responding",
        )
    }

    private fun anrAttributes(durationMs: Long, stack: String, source: String): LinkedHashMap<String, Any> {
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.CRASH_TYPE] = "anr"
        attrs[ScoutAttributes.ERROR_MESSAGE] = "Application Not Responding"
        attrs[ScoutAttributes.ANR_DURATION] = (durationMs / 1000.0).toString()
        attrs[ScoutAttributes.ANR_THRESHOLD] = ((core?.config?.anrThresholdMs ?: 5000L) / 1000.0).toString()
        attrs[ScoutAttributes.ANR_MAIN_THREAD_STACK] = stack
        attrs[ScoutAttributes.ANR_SOURCE] = source
        return attrs
    }

    fun reportError(type: String, message: String, stackTrace: String) {
        if (core?.config?.enableErrorTracking != true) return
        // Record the error as a breadcrumb first, then attach the trail (matches scout-flutter).
        core?.addBreadcrumb("error", message.ifEmpty { type })
        core?.emit(
            name = ScoutSpans.ERROR,
            attributes = mapOf(
                ScoutAttributes.ERROR_ID to randomUuidString(),
                ScoutAttributes.ERROR_TYPE to type,
                ScoutAttributes.ERROR_MESSAGE to message,
                ScoutAttributes.ERROR_STACK_TRACE to stackTrace,
                ScoutAttributes.ERROR_HANDLED to "true",
                ScoutAttributes.ERROR_HANDLING to "handled",
                ScoutAttributes.ERROR_SOURCE_TYPE to "ios",
                ScoutAttributes.BREADCRUMBS to breadcrumbsJson(),
            ),
            errorMessage = message.ifEmpty { type },
        )
    }

    fun emitGauge(name: String, value: Double, unit: String) {
        core?.emitGauge(name, value, unit)
    }

    fun reportLongTask(durationMs: Long) {
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.LONG_TASK_DURATION] = (durationMs / 1000.0).toString()
        attrs[ScoutAttributes.LONG_TASK_THRESHOLD] = ((core?.config?.longTaskThresholdMs ?: 100L) / 1000.0).toString()
        currentScreenName?.let { attrs[ScoutAttributes.SCREEN_NAME] = it }
        core?.emit(name = ScoutSpans.LONG_TASK, attributes = attrs)
    }

    fun reportFrozenFrame(durationMs: Long) {
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.FROZEN_FRAME_DURATION] = (durationMs / 1000.0).toString()
        currentScreenName?.let { attrs[ScoutAttributes.SCREEN_NAME] = it }
        core?.emit(name = ScoutSpans.FROZEN_FRAME, attributes = attrs)
    }

    fun reportTap(target: String, targetType: String, x: Double, y: Double) {
        core?.emit(
            name = ScoutSpans.USER_INTERACTION,
            attributes = mapOf(
                ScoutAttributes.UI_ID to randomUuidString(),
                ScoutAttributes.UI_TYPE to "tap",
                ScoutAttributes.UI_TARGET to target,
                ScoutAttributes.UI_TARGET_TYPE to targetType,
                ScoutAttributes.UI_TARGET_NAME_SOURCE to "accessibility",
                ScoutAttributes.UI_TARGET_PERMANENT_ID to permanentId(target, targetType),
                ScoutAttributes.UI_TARGET_X to x.toString(),
                ScoutAttributes.UI_TARGET_Y to y.toString(),
            ),
        )
        lastTapNanos = epochNanos()
        core?.addBreadcrumb("tap", target)
    }

    private fun permanentId(label: String, targetType: String): String {
        var h = 0
        for (c in "$label|$targetType") h = h * 31 + c.code
        return (h.toLong() and 0xffffffffL).toString(16)
    }

    fun logInfo(message: String) = core?.log(ScoutLogLevel.INFO, message) ?: Unit

    fun logInfo(message: String, attributes: Map<String, String>) =
        core?.log(ScoutLogLevel.INFO, message, attributes) ?: Unit

    fun logError(message: String) = core?.log(ScoutLogLevel.ERROR, message) ?: Unit

    fun logError(message: String, attributes: Map<String, String>) =
        core?.log(ScoutLogLevel.ERROR, message, attributes) ?: Unit

    fun logWarning(message: String) = core?.log(ScoutLogLevel.WARNING, message) ?: Unit

    fun logWarning(message: String, attributes: Map<String, String>) =
        core?.log(ScoutLogLevel.WARNING, message, attributes) ?: Unit

    fun logDebug(message: String) = core?.log(ScoutLogLevel.DEBUG, message) ?: Unit

    fun logDebug(message: String, attributes: Map<String, String>) =
        core?.log(ScoutLogLevel.DEBUG, message, attributes) ?: Unit

    fun logEvent(name: String) = core?.logEvent(name) ?: Unit

    fun logEvent(name: String, attributes: Map<String, String>) =
        core?.logEvent(name, attributes) ?: Unit

    fun setUser(id: String?) = core?.setUser(id) ?: Unit

    fun setUser(id: String?, attributes: Map<String, String>) = core?.setUser(id, attributes) ?: Unit

    fun setUserAttributes(attributes: Map<String, String>) = core?.setUserAttributes(attributes) ?: Unit

    fun clearUser() = core?.clearUser() ?: Unit

    /**
     * Per-user sampling decided by the app (e.g. its remote config); applies
     * from the next session start. iOS has no owner registry: the engine always
     * owns the session, so attached layers (scout-flutter) call this directly.
     */
    fun setUserSampling(value: Boolean?) = core?.setUserSampling(value) ?: Unit

    fun setSessionAttributes(attributes: Map<String, String>) =
        core?.setSessionAttributes(attributes) ?: Unit

    fun clearSessionAttributes() = core?.clearSessionAttributes() ?: Unit

    fun setAccount(id: String, name: String?) = core?.setAccount(id, name) ?: Unit

    fun clearAccount() = core?.clearAccount() ?: Unit

    fun setFeatureFlag(name: String, value: String) = core?.setFeatureFlag(name, value) ?: Unit

    fun clearFeatureFlags() = core?.clearFeatureFlags() ?: Unit

    fun addTiming(name: String) = core?.addTiming(name) ?: Unit

    fun startVital(name: String) = core?.startVital(name) ?: Unit

    fun endVital(name: String, description: String?) = core?.endVital(name, description) ?: Unit

    fun recordOperationStep(name: String, step: String, key: String?, failureReason: String?) =
        core?.recordOperationStep(name, step, key, failureReason) ?: Unit

    fun recordScreenLoad(name: String, durationMs: Long) = core?.recordScreenLoad(name, durationMs) ?: Unit

    fun recordViewSession(name: String, durationMs: Long) = core?.recordViewSession(name, durationMs) ?: Unit

    fun recordSpan(name: String, durationMs: Long, attributes: Map<String, String>) =
        core?.recordSpan(name, durationMs, attributes) ?: Unit

    fun addBreadcrumb(type: String, message: String) = core?.addBreadcrumb(type, message) ?: Unit

    fun ingestForwardedSpans(payloadJson: String) = core?.ingestForwardedSpans(payloadJson) ?: Unit

    fun ingestForwardedLogs(payloadJson: String) = core?.ingestForwardedLogs(payloadJson) ?: Unit

    fun ingestForwardedMetrics(payloadJson: String) = core?.ingestForwardedMetrics(payloadJson) ?: Unit

    fun pushBreadcrumbs(payloadJson: String) =
        core?.mergeBreadcrumbs(BridgeCodec.decodeBreadcrumbs(payloadJson)) ?: Unit

    fun setBreadcrumbs(payloadJson: String) =
        core?.replaceBreadcrumbs(BridgeCodec.decodeBreadcrumbsArray(payloadJson)) ?: Unit

    fun adoptExternalSessionId(id: String, startIso: String, sampled: Boolean) =
        core?.adoptExternalSessionId(id, startIso, sampled) ?: Unit

    fun adoptExternalSessionId(id: String, startIso: String, sampled: Boolean, samplingSource: String?) =
        core?.adoptExternalSessionId(id, startIso, sampled, samplingSource) ?: Unit

    fun bridgeContext(): String = core?.let { BridgeCodec.encodeContext(it.bridgeContext()) } ?: ""
}
