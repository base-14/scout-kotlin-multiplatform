package io.base14.scout.core

data class ScoutConfig(
    val serviceName: String,
    val endpoint: String,
    val serviceVersion: String? = null,
    val environment: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val resourceAttributes: Map<String, String> = emptyMap(),

    val sessionSampleRate: Double = 1.0,
    val alwaysCaptureErrors: Boolean = true,

    val sessionTimeoutMinutes: Int = 30,
    val maxSessionDurationMinutes: Int = 60,

    val firstPartyHosts: List<String> = emptyList(),
    val ignoreUrlPatterns: List<String> = emptyList(),

    val enableScreenTracking: Boolean = true,
    val enableTapTracking: Boolean = true,
    val enableHttpTracking: Boolean = true,
    val enableErrorTracking: Boolean = true,
    val enableCrashTracking: Boolean = true,
    val enableAnrTracking: Boolean = true,
    val enableJankTracking: Boolean = true,
    val enableLifecycleTracking: Boolean = true,
    val enableStartupTracking: Boolean = true,
    val enableLogging: Boolean = true,
    val enableMetrics: Boolean = true,
    val enableMemoryMetrics: Boolean = false,
    val enableCpuMetrics: Boolean = false,
    val enableFrameMetrics: Boolean = false,

    val exportIntervalSeconds: Int = 30,
    val maxExportBatchSize: Int = 512,
    val maxQueueSize: Int = 2048,
    val maxRetries: Int = 0,
    val metricExportIntervalSeconds: Int? = null,
    val vitalsCollectionIntervalSeconds: Int = 60,

    val offlineBufferEnabled: Boolean = false,

    val anrThresholdMs: Long = 5_000,
    val longTaskThresholdMs: Long = 100,
    val frozenFrameThresholdMs: Long = 700,

    val maxOfflineStorageMb: Int = 5,

    val role: ScoutRole = ScoutRole.AUTO,

    /**
     * Last look at every span, log and metric before it is exported. Edit
     * `attributes` in place to change what is sent, or return `false` to drop
     * it. Runs once per item sent, on any thread, with every attribute it will be
     * exported with: a span started and ended separately (an HTTP call, a
     * screen) is filtered when it ends, so attributes added at end are
     * included. A dropped screen still keeps the spans recorded on it in one
     * trace. `name` is the span or metric name, or [ScoutBeforeSend.LOG] for a
     * log, whose message and severity are in `attributes` under
     * [ScoutBeforeSend.LOG_MESSAGE] and [ScoutBeforeSend.LOG_SEVERITY] and can
     * be edited there. A filter that throws drops the item, and anything sent
     * to Scout from inside the filter is dropped. A screen is also filtered when
     * it starts, for the copy kept on the device in case the app dies on it.
     */
    val beforeSend: ((name: String, attributes: MutableMap<String, Any>) -> Boolean)? = null,

    val debugLogging: Boolean = false,

    /**
     * Per-user sampling decided by the app, e.g. from its own remote config.
     * `true` keeps the user's sessions, `false` drops their spans (logs and
     * metrics still flow), and `null` falls back to [sessionSampleRate].
     * Applies from the next session start. See `Scout.setUserSampling`.
     */
    val userSampling: Boolean? = null,

    /**
     * Whether RUM runs for this launch. `false` is a kill switch: no session is
     * created or resumed, nothing is exported (errors and crashes included) and
     * nothing is buffered for later. Not persisted, so pass the value your app
     * wants on every launch. Flip it at runtime with `Scout.setEnabled`.
     */
    val enabled: Boolean = true,

    /**
     * iOS: also send each KSCrash crash as an `app_crash` span (with `crash.legacy_sibling` =
     * "true") next to its `native_crash`, as releases before 0.1.15 did, so filters and
     * dashboards keyed on `app_crash` keep working. The RUM crash view counts the native_crash
     * only. Turn off once nothing relies on it. No effect on Android.
     */
    val emitIosAppCrashSibling: Boolean = true,
) {
    val effectiveExportIntervalSeconds: Int get() = exportIntervalSeconds.coerceAtLeast(1)
    val effectiveMaxExportBatchSize: Int get() = maxExportBatchSize.coerceAtLeast(1)
    val effectiveMaxQueueSize: Int get() = maxQueueSize.coerceAtLeast(1)
    val effectiveMaxRetries: Int get() = maxRetries.coerceAtLeast(0)
    val effectiveVitalsCollectionIntervalSeconds: Int get() = vitalsCollectionIntervalSeconds.coerceAtLeast(1)
    val effectiveMetricExportIntervalSeconds: Int
        get() = (metricExportIntervalSeconds ?: exportIntervalSeconds).coerceAtLeast(1)

    init {
        require(serviceName.isNotBlank()) { "ScoutConfig.serviceName must not be blank" }
        require(endpoint.isNotBlank()) { "ScoutConfig.endpoint must not be blank" }
        require(sessionSampleRate in 0.0..100.0) { "sessionSampleRate must be 0..100" }
    }
}

enum class ScoutRole { AUTO, OWNER, ATTACHED }

/** What [ScoutConfig.beforeSend] sees for a log. */
object ScoutBeforeSend {
    /** The `name` a log is filtered under. */
    const val LOG = "log"

    /** The log message. Edit it to change what is sent; it is not exported as an attribute. */
    const val LOG_MESSAGE = "log.message"

    /** The log severity: DEBUG, INFO, WARN (or WARNING) or ERROR. Other values are ignored. */
    const val LOG_SEVERITY = "log.severity"
}
