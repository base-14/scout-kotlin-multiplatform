import Foundation

// Swift copies of the Kotlin key constants, which apps that import only ScoutKit can't see.
// SwiftKeysSyncTest (scout-core jvmTest) fails if these drift from the Kotlin ones.
extension Scout {
    /// What `beforeSend` sees for a log: its `name`, and the `attributes` keys holding its
    /// message and severity. Both can be edited; neither is exported as an attribute.
    public enum BeforeSend {
        /// The `name` a log is filtered under.
        public static let log = "log"
        /// The log message. Edit it to change what is sent.
        public static let logMessage = "log.message"
        /// The log severity: DEBUG, INFO, WARN (or WARNING) or ERROR. Other values are ignored.
        public static let logSeverity = "log.severity"
    }

    /// Attribute keys the SDK sets on spans, logs and metrics.
    public enum Attributes {
        public static let sessionId = "session.id"
        public static let sessionType = "session.type"
        public static let sessionSampleRate = "session.sample_rate"
        public static let sessionSampled = "session.sampled"
        public static let sessionSamplingSource = "session.sampling_source"
        public static let sessionStartTime = "session.start_time"
        public static let sessionPreviousId = "session.previous_id"

        public static let userId = "user.id"
        public static let userAnonymousId = "user.anonymous_id"

        public static let screenName = "screen.name"
        public static let screenLoadTime = "screen.load_time"
        public static let viewId = "view.id"
        public static let viewLoadingType = "view.loading_type"
        public static let viewIsActive = "view.is_active"
        public static let viewReferrer = "view.referrer"
        public static let viewTimeSpent = "view.time_spent"

        public static let appStartupType = "app_startup.type"
        public static let appStartupDuration = "app_startup.duration"

        public static let appLifecycleId = "app_lifecycle.id"
        public static let appLifecycleState = "app_lifecycle.state"
        public static let appLifecyclePreviousState = "app_lifecycle.previous_state"
        public static let appLifecycleTimestamp = "app_lifecycle.timestamp"

        public static let uiId = "user_interaction.id"
        public static let uiType = "user_interaction.type"
        public static let uiTarget = "user_interaction.target"
        public static let uiTargetType = "user_interaction.target.type"
        public static let uiTargetNameSource = "user_interaction.target.name_source"
        public static let uiTargetPermanentId = "user_interaction.target.permanent_id"
        public static let uiTargetX = "user_interaction.target.x"
        public static let uiTargetY = "user_interaction.target.y"

        public static let httpMethod = "http.request.method"
        public static let urlFull = "url.full"
        public static let httpStatusCode = "http.response.status_code"
        public static let httpBodySize = "http.response.body.size"
        public static let httpRoute = "http.route"
        public static let httpDurationMs = "http.duration_ms"
        public static let httpError = "http.error"

        public static let errorId = "error.id"
        public static let errorType = "error.type"
        public static let errorMessage = "error.message"
        public static let errorStackTrace = "error.stack_trace"
        public static let errorHandled = "error.handled"
        public static let errorHandling = "error.handling"
        public static let errorSource = "error.source"
        public static let errorSourceType = "error.source_type"
        public static let errorFingerprint = "error.fingerprint"
        public static let errorTimeSinceAppStartMs = "error.time_since_app_start_ms"
        public static let breadcrumbs = "breadcrumbs"

        public static let crashType = "crash.type"
        public static let crashReason = "crash.reason"
        public static let crashTimestamp = "crash.timestamp"
        public static let crashStackTrace = "crash.stack_trace"
        public static let crashLastScreen = "crash.last_screen"
        public static let crashPreviousSessionId = "crash.previous_session_id"
        public static let crashStartedAt = "crash.started_at"
        public static let crashStatus = "crash.status"
        public static let crashThreadName = "crash.thread_name"
        public static let crashSource = "crash.source"
        public static let crashSignal = "crash.signal"
        public static let crashSignalNumber = "crash.signal_number"
        public static let crashSessionSource = "crash.session_source"
        public static let crashOsReasonName = "crash.os_reason_name"
        public static let crashLegacySibling = "crash.legacy_sibling"

        public static let anrDuration = "anr.duration"
        public static let anrThreshold = "anr.threshold"
        public static let anrMainThreadStack = "anr.main_thread_stack"
        public static let anrThreadsJson = "anr.threads_json"
        public static let anrThreadCount = "anr.thread_count"
        public static let anrSource = "anr.source"
        public static let anrBinaryImagesJson = "anr.binary_images_json"
        public static let longTaskDuration = "long_task.duration"
        public static let longTaskThreshold = "long_task.threshold"
        public static let frozenFrameDuration = "frozen_frame.duration"

        public static let vitalName = "vital.name"
        public static let vitalDuration = "vital.duration"
        public static let vitalDurationMs = "vital.duration_ms"
        public static let vitalType = "vital.type"
        public static let vitalFromScreen = "vital.from_screen"
        public static let vitalToScreen = "vital.to_screen"
    }

    /// Span names, as `beforeSend` receives them in `name`.
    public enum Spans {
        public static let screenView = "screen_view"
        public static let screenLoad = "screen_load"
        public static let viewSession = "view_session"
        public static let appStartup = "app_startup"
        public static let appLifecycleChanged = "app_lifecycle.changed"
        public static let userInteraction = "user_interaction"
        public static let httpRequest = "http.request"
        public static let error = "error"
        public static let appCrash = "app_crash"
        public static let appUncleanExit = "app_unclean_exit"
        public static let nativeCrash = "native_crash"
        public static let anr = "anr"
        public static let longTask = "long_task"
        public static let frozenFrame = "frozen_frame"
        public static let appVital = "app_vital"
    }
}
