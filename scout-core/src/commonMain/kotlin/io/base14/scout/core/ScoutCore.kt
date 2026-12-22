@file:OptIn(ExperimentalObjCRefinement::class)

package io.base14.scout.core

import io.base14.scout.core.breadcrumb.Breadcrumb
import io.base14.scout.core.breadcrumb.BreadcrumbBuffer
import io.base14.scout.core.export.MetricPoint
import io.base14.scout.core.export.OtlpJsonSerializer
import io.base14.scout.core.export.ScoutLogLevel
import io.base14.scout.core.export.ScoutMetricEmitter
import io.base14.scout.core.export.ScoutNoopLogRecordProcessor
import io.base14.scout.core.export.ScoutNoopSpanProcessor
import io.base14.scout.core.export.ScoutOtlpJsonLogRecordExporter
import io.base14.scout.core.export.ScoutOtlpJsonSpanExporter
import io.base14.scout.core.export.SpanResurrector
import io.base14.scout.core.identity.Identity
import io.base14.scout.core.internal.putAny
import io.base14.scout.core.platform.KeyValueStore
import io.base14.scout.core.platform.ScoutLock
import io.base14.scout.core.platform.ThreadFlag
import io.base14.scout.core.platform.epochMillis
import io.base14.scout.core.platform.epochNanos
import io.base14.scout.core.platform.isoUtc
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.platform.systemFileSystem
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutResourceAttributes
import io.base14.scout.core.semantics.ScoutSpans
import io.base14.scout.core.session.SessionManager
import io.base14.scout.core.session.SessionRecord
import io.ktor.client.HttpClient
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.createOpenTelemetry
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.export.batchLogRecordProcessor
import io.opentelemetry.kotlin.logging.export.persistingLogRecordProcessor
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.Tracer
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.export.batchSpanProcessor
import io.opentelemetry.kotlin.tracing.export.persistingSpanProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Path
import okio.Path.Companion.toPath
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class ScoutCore(
    val config: ScoutConfig,
    private val store: KeyValueStore,
    private val httpClient: HttpClient,
    platformResourceAttributes: Map<String, String>,
    cacheDirPath: String?,
    clock: () -> Long,
    /**
     * This process's facts for the foreground marker behind `app_unclean_exit`. Null in a
     * secondary process (Android `:service` etc.), which must never read, write or clear the
     * main process's marker.
     */
    private val processFacts: ProcessFacts?,
    /** Where the foreground marker lives; its own file on Android, so its writes stay small. */
    private val markerStore: KeyValueStore,
) {
    /** The constructor as released before the foreground marker (which stays off with it); same signature. */
    constructor(
        config: ScoutConfig,
        store: KeyValueStore,
        httpClient: HttpClient,
        platformResourceAttributes: Map<String, String> = emptyMap(),
        cacheDirPath: String? = null,
        clock: () -> Long = ::epochMillis,
    ) : this(config, store, httpClient, platformResourceAttributes, cacheDirPath, clock, null, store)

    private val cacheDir: Path? = cacheDirPath?.toPath()

    /**
     * The previous process, when it died in the foreground. Read before the session manager
     * below rewrites the persisted session; handed out once by [takeUncleanExit].
     */
    private var uncleanExitAtLaunch: UncleanExit? =
        if (processFacts == null) {
            null
        } else {
            runCatching {
                UncleanExit.from(
                    markerStore.getString(KEY_FOREGROUND_SINCE),
                    store.getString(SessionManager.KEY),
                    store.getString(KEY_ACTIVE_ROOT),
                )
            }.getOrNull()
        }

    val sessionManager = SessionManager(config, store, clock)
    val identity = Identity(store)
    val breadcrumbs = BreadcrumbBuffer(store = store)

    /**
     * When the previous process left RUM disabled, the moment it was turned off.
     * Crash reports and exit records from at or after it happened while disabled
     * and are never replayed. Read before this launch rewrites the marker.
     */
    private val disabledSinceAtLaunch: Long? = store.getString(KEY_DISABLED_SINCE)?.toLongOrNull()

    /** Serialises enable/disable transitions and the deferred-until-enabled queue. */
    private val enableLock = ScoutLock()

    /** Bumped on every transition, so spans started before one are dropped when they end. */
    @Volatile private var generation = 0

    /** Closed while disabled (after the disable-time flush), so no OTLP request is made at all. */
    @Volatile private var exportOpen = config.enabled

    private val deferredUntilEnabled = ArrayList<() -> Unit>()

    private val resourceAttrs: Map<String, String> = buildResourceAttrs(platformResourceAttributes)

    private val flushScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val offlineDir: Path? = cacheDir?.div("scout_offline")
    private var spanProcessor: SpanProcessor? = null
    private var logProcessor: LogRecordProcessor? = null

    // Declared before [otel], whose exporter reports into them.
    private val exportCountLock = ScoutLock()
    private var spanExportsOk = 0L
    private var spanExportsFailed = 0L

    private fun countSpanExport(ok: Boolean) {
        exportCountLock.withLock { if (ok) spanExportsOk++ else spanExportsFailed++ }
    }

    private fun spanExportCounts(): Pair<Long, Long> = exportCountLock.withLock { spanExportsOk to spanExportsFailed }

    private val otel: OpenTelemetry = createOpenTelemetry {
        serviceName = config.serviceName
        resource {
            for ((k, v) in resourceAttrs) setStringAttribute(k, v)
        }
        tracerProvider {
            export {
                val exporter =
                    ScoutOtlpJsonSpanExporter(
                        config.endpoint,
                        exportHeaders(),
                        httpClient,
                        config.debugLogging,
                        config.effectiveMaxRetries,
                        exportAllowed = { exportOpen },
                        onExported = { ok -> runCatching { countSpanExport(ok) } },
                    ).also { it.onSpansExported = ::replaySpansExported }
                val dir = offlineDir
                val processor = if (config.offlineBufferEnabled && dir != null) {
                    persistingSpanProcessor(
                        ScoutNoopSpanProcessor,
                        exporter,
                        dir,
                        maxQueueSize = config.effectiveMaxQueueSize,
                        scheduleDelayMs = config.effectiveExportIntervalSeconds * 1000L,
                        maxExportBatchSize = config.effectiveMaxExportBatchSize,
                    )
                } else {
                    batchSpanProcessor(
                        exporter,
                        maxQueueSize = config.effectiveMaxQueueSize,
                        scheduleDelayMs = config.effectiveExportIntervalSeconds * 1000L,
                        maxExportBatchSize = config.effectiveMaxExportBatchSize,
                    )
                }
                spanProcessor = processor
                processor
            }
        }
        if (config.enableLogging) {
            loggerProvider {
                export {
                    val logExporter =
                        ScoutOtlpJsonLogRecordExporter(
                            config.endpoint,
                            exportHeaders(),
                            httpClient,
                            config.debugLogging,
                            config.effectiveMaxRetries,
                        ) { exportOpen }
                    val dir = offlineDir
                    val processor = if (config.offlineBufferEnabled && dir != null) {
                        persistingLogRecordProcessor(
                            ScoutNoopLogRecordProcessor,
                            logExporter,
                            dir,
                            maxQueueSize = config.effectiveMaxQueueSize,
                            scheduleDelayMs = config.effectiveExportIntervalSeconds * 1000L,
                            maxExportBatchSize = config.effectiveMaxExportBatchSize,
                        )
                    } else {
                        batchLogRecordProcessor(
                            logExporter,
                            maxQueueSize = config.effectiveMaxQueueSize,
                            scheduleDelayMs = config.effectiveExportIntervalSeconds * 1000L,
                            maxExportBatchSize = config.effectiveMaxExportBatchSize,
                        )
                    }
                    logProcessor = processor
                    processor
                }
            }
        }
    }

    private val tracer: Tracer =
        otel.tracerProvider.getTracer(SCOUT_SCOPE_NAME, version = SCOUT_SDK_VERSION)

    private val logger: Logger =
        otel.loggerProvider.getLogger(SCOUT_SCOPE_NAME, version = SCOUT_SDK_VERSION)

    private val metricEmitter = ScoutMetricEmitter(
        endpoint = config.endpoint,
        extraHeaders = exportHeaders(),
        httpClient = httpClient,
        resourceAttrs = resourceAttrs + (ScoutResourceAttributes.SERVICE_NAME to config.serviceName),
        scopeName = SCOUT_SCOPE_NAME,
        scopeVersion = SCOUT_SDK_VERSION,
        maxExportBatchSize = config.effectiveMaxExportBatchSize,
        maxQueueSize = config.effectiveMaxQueueSize,
        exportIntervalSeconds = config.effectiveMetricExportIntervalSeconds,
        maxRetries = config.effectiveMaxRetries,
        debug = config.debugLogging,
        exportAllowed = { exportOpen },
    )

    private val resurrector = SpanResurrector(config.endpoint, exportHeaders(), httpClient)

    init {
        if (config.enabled) {
            store.remove(KEY_DISABLED_SINCE)
        } else {
            markDisabledSince()
        }
        if (config.debugLogging) {
            println("SCOUTDBG enabled=${config.enabled}" + if (config.enabled) "" else " (no session, nothing exported)")
        }
        val dir = offlineDir
        if (config.offlineBufferEnabled && dir != null) {
            runCatching { systemFileSystem().createDirectories(dir) }
            flushScope.launch {
                val intervalMs = config.effectiveExportIntervalSeconds * 1000L
                while (isActive) {
                    delay(intervalMs)
                    pruneOfflineStorage()
                }
            }
        }
    }

    /** Whether RUM is currently on. See [setEnabled]. */
    val isEnabled: Boolean get() = sessionManager.isEnabled

    /**
     * Runtime kill switch. Turning off flushes what was already recorded (async,
     * best effort), ends the session, then drops everything: spans, logs,
     * metrics, errors and crashes, regardless of `alwaysCaptureErrors`. Spans
     * still open are dropped when they end. Turning on starts a fresh session
     * with sampling resolved like any new session, then runs the work deferred
     * with [runWhenEnabled] (e.g. replaying crashes from an earlier enabled
     * run). Setting the current value is a no-op. Not persisted.
     */
    fun setEnabled(value: Boolean) {
        val deferred = enableLock.withLock {
            if (value) enableLocked() else disableLocked()
        }
        for (block in deferred) runCatching { block() }
    }

    private fun disableLocked(): List<() -> Unit> {
        if (!sessionManager.disable()) return emptyList()
        val gen = ++generation
        currentRootContext = null
        clearActiveRoot()
        attrLock.withLock { vitalStarts.clear() }
        markDisabledSince()
        // The session ended on purpose: whatever happens to the process next is not a crash of it.
        clearForegroundMarker()
        if (config.debugLogging) println("SCOUTDBG enabled=false (session ended, telemetry dropped)")
        // Flush what was recorded while enabled, then close the gate so nothing else leaves.
        flushScope.launch {
            runCatching { spanProcessor?.forceFlush() }
            runCatching { logProcessor?.forceFlush() }
            runCatching { metricEmitter.flushNow() }
            enableLock.withLock { if (generation == gen) exportOpen = false }
        }
        return emptyList()
    }

    private fun enableLocked(): List<() -> Unit> {
        if (!sessionManager.enable()) return emptyList()
        generation++
        exportOpen = true
        runCatching { store.remove(KEY_DISABLED_SINCE) }
        if (inForeground) writeForegroundMarker()
        if (config.debugLogging) println("SCOUTDBG enabled=true session=${sessionManager.sessionId()}")
        val deferred = ArrayList(deferredUntilEnabled)
        deferredUntilEnabled.clear()
        return deferred
    }

    /**
     * Runs [block] now if RUM is on, otherwise at the next [setEnabled] (true).
     * Used for work that must wait for an enabled point, such as replaying
     * crash reports kept from an earlier enabled run.
     */
    fun runWhenEnabled(block: () -> Unit) {
        val runNow = enableLock.withLock {
            if (!isEnabled) deferredUntilEnabled.add(block)
            isEnabled
        }
        if (runNow) block()
    }

    /**
     * True when [epochMillis] falls in the stretch the previous process spent
     * disabled. Crash and exit reports from then must never be replayed.
     */
    fun occurredWhileDisabled(epochMillis: Long): Boolean =
        disabledSinceAtLaunch?.let { epochMillis >= it } ?: false

    /**
     * [occurredWhileDisabled] for a crash report's raw timestamp (epoch seconds,
     * millis or micros, or ISO 8601 as KSCrash's report store returns it). When the
     * previous process ended disabled and the time cannot be read, the report
     * is treated as disabled-time and dropped.
     */
    fun crashReportOccurredWhileDisabled(rawTimestamp: String?): Boolean {
        if (disabledSinceAtLaunch == null) return false
        val millis = rawTimestamp?.trim()?.let(::crashTimestampMillis) ?: return true
        return occurredWhileDisabled(millis)
    }

    /**
     * Records a crash caught in-process (iOS KSCrash) so a later MetricKit report of the same
     * crash is recognised as a copy by [absorbMetricKitCopy].
     */
    fun recordInProcessCrash(
        rawTimestamp: String?,
        buildVersion: String?,
        signal: Int?,
    ) {
        val millis = rawTimestamp?.trim()?.let(::crashTimestampMillis) ?: return
        noteDeathReported(millis)
        runCatching {
            val recent = MetricKitCrashes.decode(store.getString(KEY_IN_PROCESS_CRASHES))
            val crash = MetricKitCrashes.InProcessCrash(millis, buildVersion?.takeIf { it.isNotEmpty() }, signal)
            // A report sent again on a later launch (see [replaySaved]) is the same crash.
            if (crash in recent) return@runCatching
            recent.add(crash)
            store.putString(KEY_IN_PROCESS_CRASHES, MetricKitCrashes.encode(recent, epochMillis()))
        }
    }

    /**
     * True when this MetricKit crash report copies an in-process crash recorded by
     * [recordInProcessCrash]; that crash is then used up, so it absorbs one report only.
     */
    fun absorbMetricKitCopy(
        windowBegin: Long,
        windowEnd: Long,
        buildVersion: String?,
        signal: Int?,
        terminationReason: String?,
    ): Boolean =
        runCatching {
            val recent = MetricKitCrashes.decode(store.getString(KEY_IN_PROCESS_CRASHES))
            val absorbed =
                MetricKitCrashes.absorbDuplicate(
                    recent,
                    windowBegin,
                    windowEnd,
                    buildVersion?.takeIf { it.isNotEmpty() },
                    signal,
                    terminationReason,
                )
            if (absorbed) store.putString(KEY_IN_PROCESS_CRASHES, MetricKitCrashes.encode(recent, epochMillis()))
            absorbed
        }.getOrDefault(false)

    /**
     * Called by the in-process ANR watchdog right after it emitted an `anr`. The OS may kill the
     * process for the same hang seconds later, so the span is exported now, off the caller's
     * thread. Once it is, the hang is remembered, so the OS's own report of it (Android exit
     * info's `REASON_ANR`, iOS MetricKit's hang diagnostic) is not counted again. Not remembered
     * when the export fails: two reports of one hang beat none. With the offline buffer on, the
     * persisting processor writes the batch to disk before it tries the upload, and a later launch
     * uploads it if that fails, so any upload attempt counts as delivered. A periodic batch
     * exported at the same moment moves the same counters, which errs toward double counting.
     */
    @HiddenFromObjC
    fun flushAfterInProcessAnr(
        startMillis: Long,
        durationMs: Long,
        pid: Int? = null,
    ) = flushAfterInProcessAnr(startMillis, durationMs, pid) {}

    /**
     * As [flushAfterInProcessAnr]; [onDelivered] runs once the span is out (off the caller's
     * thread), or at once when no span is sent (disabled, or a session sampled out). It doesn't
     * run when the export fails, so a caller keeping the report for a retry keeps it. Delivery is
     * read from the exporter's counters, not the span: a span the periodic export sent before
     * this flush leaves them unmoved and reads as not delivered, so such a caller can, rarely,
     * send it twice.
     */
    @HiddenFromObjC
    fun flushAfterInProcessAnr(
        startMillis: Long,
        durationMs: Long,
        pid: Int?,
        onDelivered: () -> Unit,
    ) {
        if (!isEnabled || !shouldEmit(ScoutSpans.ANR, sessionManager.sampled())) {
            runCatching { onDelivered() }
            return
        }
        hangLock.withLock {
            lastHangStart = startMillis
            lastHangRecoveredAt = null
        }
        flushScope.launch {
            val (okBefore, failedBefore) = spanExportCounts()
            runCatching { spanProcessor?.forceFlush() }
            // The processor's flush result doesn't say whether the upload worked; the exporter does.
            val (okAfter, failedAfter) = spanExportCounts()
            val delivered =
                if (offlineBuffered) {
                    okAfter > okBefore || failedAfter > failedBefore
                } else {
                    okAfter > okBefore && failedAfter == failedBefore
                }
            if (delivered) {
                recordInProcessHang(InProcessHangs.Hang(startMillis, durationMs, pid))
                runCatching { onDelivered() }
            }
        }
    }

    private val hangLock = ScoutLock()

    /** Spans go through the persisting processor (see [flushAfterInProcessAnr]). */
    private val offlineBuffered: Boolean get() = config.offlineBufferEnabled && offlineDir != null

    /** The last hang this process reported, and when the main thread answered again after it. */
    private var lastHangStart: Long? = null
    private var lastHangRecoveredAt: Long? = null

    private fun recordInProcessHang(hang: InProcessHangs.Hang) {
        hangLock.withLock {
            // It may have recovered before its export finished.
            val recovered = if (lastHangStart == hang.startMillis) lastHangRecoveredAt else null
            updateHangs { it.add(hang.copy(recoveredAtMillis = recovered)) }
        }
    }

    private fun updateHangs(change: (MutableList<InProcessHangs.Hang>) -> Unit) {
        runCatching {
            val recent = InProcessHangs.decode(store.getString(KEY_IN_PROCESS_HANGS))
            change(recent)
            store.putStringDurable(KEY_IN_PROCESS_HANGS, InProcessHangs.encode(recent, epochMillis()))
        }
    }

    /**
     * The watchdog saw the main thread answer again after the hang it reported last. A later ANR
     * kill of this process is then another hang, which that report must not absorb.
     */
    @HiddenFromObjC
    fun markInProcessHangRecovered() {
        hangLock.withLock {
            val start = lastHangStart ?: return@withLock
            if (lastHangRecoveredAt != null) return@withLock
            val now = epochMillis()
            lastHangRecoveredAt = now
            updateHangs { recent ->
                val i = recent.indexOfLast { it.startMillis == start && it.recoveredAtMillis == null }
                if (i >= 0) recent[i] = recent[i].copy(recoveredAtMillis = now)
            }
        }
    }

    /**
     * Drops hangs of processes other than [currentPid], once exit info has read their exit
     * records: they can't match any later record, and a reused pid must not find them.
     */
    @HiddenFromObjC
    fun pruneInProcessHangs(currentPid: Int) {
        // A secondary process would drop the main process's live hangs.
        if (processFacts == null) return
        hangLock.withLock { updateHangs { recent -> recent.removeAll { it.pid != null && it.pid != currentPid } } }
    }

    private fun absorbHang(match: (MutableList<InProcessHangs.Hang>) -> Boolean): Boolean =
        hangLock.withLock {
            runCatching {
                val recent = InProcessHangs.decode(store.getString(KEY_IN_PROCESS_HANGS))
                val absorbed = match(recent)
                if (absorbed) store.putStringDurable(KEY_IN_PROCESS_HANGS, InProcessHangs.encode(recent, epochMillis()))
                absorbed
            }.getOrDefault(false)
        }

    /**
     * True when an exit record's ANR kill of [pid] at [exitMillis] ends a hang the watchdog
     * already reported. Only the main process matches (and so uses up) hangs.
     */
    @HiddenFromObjC
    fun anrExitAlreadyReported(
        exitMillis: Long,
        pid: Int? = null,
    ): Boolean = processFacts != null && absorbHang { InProcessHangs.absorbAnrExit(it, exitMillis, pid) }

    /** True when this MetricKit hang report copies a hang the watchdog already reported. */
    @HiddenFromObjC
    fun absorbMetricKitHang(
        windowBegin: Long,
        windowEnd: Long,
        durationMs: Long,
    ): Boolean = absorbHang { InProcessHangs.absorbMetricKitHang(it, windowBegin, windowEnd, durationMs) }

    /**
     * The session a report delivered a launch or more after the fact belongs to, for a MetricKit
     * payload window: the recorded session running at its start, when the window is narrow
     * enough to tell (older iOS delivered day-long ones). Otherwise the delivering session is
     * kept. Either way `crash.session_source` says which.
     */
    @HiddenFromObjC
    fun metricKitSessionAttrs(
        windowBegin: Long,
        windowEnd: Long,
    ): Map<String, Any> {
        // MetricKit rounds the window start down to the minute.
        val crashed =
            if (windowEnd - windowBegin in 0..MAX_SESSION_WINDOW_MS) {
                sessionManager.sessionAt(windowBegin, roundedToMinute = true)
            } else {
                null
            }
        return crashedSessionAttrs(crashed)
    }

    /** As [metricKitSessionAttrs], for a crash whose time is known (KSCrash). */
    @HiddenFromObjC
    fun crashTimeSessionAttrs(rawTimestamp: String?): Map<String, Any> {
        val millis = rawTimestamp?.trim()?.let(::crashTimestampMillis)
        return crashedSessionAttrs(millis?.let(sessionManager::sessionAt))
    }

    /** As [crashTimeSessionAttrs], for a time in epoch milliseconds (an exit record's). */
    @HiddenFromObjC
    fun sessionAttrsAt(epochMillis: Long): Map<String, Any> = crashedSessionAttrs(sessionManager.sessionAt(epochMillis))

    private fun crashedSessionAttrs(crashed: SessionRecord?): Map<String, Any> =
        if (crashed == null) {
            mapOf(ScoutAttributes.CRASH_SESSION_SOURCE to SESSION_AT_DELIVERY)
        } else {
            mapOf(
                ScoutAttributes.SESSION_ID to crashed.id,
                ScoutAttributes.SESSION_START_TIME to isoUtc(crashed.startedAt),
                ScoutAttributes.CRASH_SESSION_SOURCE to SESSION_AT_CRASH,
            )
        }

    @Volatile private var inForeground = false

    /** Whether this process wrote the foreground marker (and so may clear it). */
    @Volatile private var foregroundMarkerWritten = false

    /**
     * Marker writes, off the caller's (main) thread and one at a time, so they land in the order
     * they were made: a late arming write must not undo a clearing one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val markerScope = CoroutineScope(Dispatchers.Default.limitedParallelism(1) + SupervisorJob())

    private fun writeMarker(block: () -> Unit) {
        markerScope.launch { runCatching(block) }
    }

    /** Waits for the marker writes made so far (tests). */
    internal suspend fun awaitMarkerWrites() = markerScope.launch {}.join()

    /**
     * The app became active. Until [markBackground], a death of this process is reported on the
     * next launch as `app_unclean_exit` unless a crash handler reports it.
     */
    @HiddenFromObjC
    fun markForeground() {
        if (processFacts == null) return
        enableLock.withLock {
            inForeground = true
            if (isEnabled) writeForegroundMarker()
        }
    }

    /** The app stopped being active (background, app switcher) or is shutting down cleanly. */
    @HiddenFromObjC
    fun markBackground() {
        if (processFacts == null) return
        enableLock.withLock {
            inForeground = false
            clearForegroundMarker()
        }
    }

    private fun writeForegroundMarker() {
        val facts = processFacts ?: return
        if (foregroundMarkerWritten) return
        val raw = UncleanExit.encodeMarker(ForegroundMarker.of(epochMillis(), facts))
        writeMarker { markerStore.putStringDurable(KEY_FOREGROUND_SINCE, raw) }
        foregroundMarkerWritten = true
    }

    /** Only this process's marker: a launch that starts disabled leaves the previous one for later. */
    private fun clearForegroundMarker() {
        if (!foregroundMarkerWritten) return
        writeMarker { markerStore.removeDurable(KEY_FOREGROUND_SINCE) }
        foregroundMarkerWritten = false
    }

    private val deathLock = ScoutLock()
    private val reportedDeaths = ArrayList<Long>()

    /**
     * A crash of an earlier process was reported this launch, at [epochMillis] (its crash time).
     * The previous process's unclean exit is then not reported as well.
     */
    @HiddenFromObjC
    fun noteDeathReported(epochMillis: Long) {
        deathLock.withLock { reportedDeaths.add(epochMillis) }
    }

    /**
     * The previous process's death in the foreground, when nothing else explains it: no crash
     * was reported for a time after it came to the foreground (JVM replay, NDK drain, KSCrash
     * drain and exit info mark theirs), the device didn't reboot and the app and OS weren't
     * updated in between, no debugger ran it, the watchdog didn't report it dying in a hang, and
     * that death wasn't already reported. Run after the crash replays. Handed out once.
     */
    @HiddenFromObjC
    fun takeUncleanExit(): UncleanExit? {
        val facts = processFacts ?: return null
        val exit =
            enableLock.withLock {
                val e = uncleanExitAtLaunch?.takeIf { isEnabled } ?: return@withLock null
                uncleanExitAtLaunch = null
                // Used up, unless this launch already replaced it with its own.
                writeMarker {
                    if (markerStore.getString(KEY_FOREGROUND_SINCE) == e.markerRaw) markerStore.removeDurable(KEY_FOREGROUND_SINCE)
                }
                e
            } ?: return null
        if (occurredWhileDisabled(exit.foregroundSinceMillis)) return null
        if (exit.explainedBy(facts)) return null
        if (markerStore.getString(KEY_UNCLEAN_EXIT_REPORTED_SESSION) == reportedKey(exit)) return null
        val since = exit.foregroundSinceMillis - DEATH_CLOCK_SLACK_MS
        val reported = deathLock.withLock { reportedDeaths.any { it >= since } } || readReportedCrashes().any { it >= since }
        if (reported || diedInReportedHang(exit)) return null
        return exit
    }

    /**
     * The watchdog reported a hang of the dead process after it came to the foreground and saw
     * no recovery: the OS killed it for that ANR (before Android 11 no exit record says so), and
     * the anr already counts the death. A hang whose export failed was never saved, so that
     * death is still reported: two reports beat none.
     */
    private fun diedInReportedHang(exit: UncleanExit): Boolean {
        val pid = exit.pid ?: return false
        return hangLock.withLock {
            InProcessHangs.decode(store.getString(KEY_IN_PROCESS_HANGS)).any {
                it.pid == pid && it.recoveredAtMillis == null && it.reportedAtMillis >= exit.foregroundSinceMillis
            }
        }
    }

    /**
     * One report per death. Unlike scout-react (session only), keyed on the foreground stretch
     * too, so two deaths in one session (resumed by the next launch) are both reported.
     */
    private fun reportedKey(exit: UncleanExit) = "${exit.sessionId}@${exit.foregroundSinceMillis}"

    /**
     * Emits `app_unclean_exit` for [exit], in the session that died, at its last activity, as
     * scout-react does. Not error-class: it is gated by the dead session's own sampling decision,
     * never the current one's.
     */
    @HiddenFromObjC
    fun emitUncleanExit(
        exit: UncleanExit,
        osReasonName: String? = null,
    ) {
        if (!isEnabled) return
        val attrs = LinkedHashMap<String, Any>()
        attrs[ScoutAttributes.SESSION_ID] = exit.sessionId
        attrs[ScoutAttributes.SESSION_START_TIME] = exit.sessionStartIso
        attrs[ScoutAttributes.CRASH_PREVIOUS_SESSION_ID] = exit.sessionId
        attrs[ScoutAttributes.CRASH_STARTED_AT] = exit.sessionStartIso
        attrs[ScoutAttributes.CRASH_TIMESTAMP] = isoUtc(exit.lastActiveMillis)
        attrs[ScoutAttributes.CRASH_STATUS] = "session_marker"
        attrs[ScoutAttributes.CRASH_TYPE] = "unclean_termination"
        exit.lastScreen?.let { attrs[ScoutAttributes.CRASH_LAST_SCREEN] = it }
        attrs[ScoutAttributes.BREADCRUMBS] = breadcrumbs.previousSessionJson
        osReasonName?.let { attrs[ScoutAttributes.CRASH_OS_REASON_NAME] = it }
        val at = exit.lastActiveMillis * 1_000_000L
        emitSpanAs(exit.sampled, ScoutSpans.APP_UNCLEAN_EXIT, attrs, at, at, StatusData.Unset, SpanKind.INTERNAL)
        val key = reportedKey(exit)
        writeMarker { markerStore.putStringDurable(KEY_UNCLEAN_EXIT_REPORTED_SESSION, key) }
    }

    @OptIn(ExperimentalTime::class)
    private fun crashTimestampMillis(raw: String): Long? {
        raw.toLongOrNull()?.let { v ->
            return when {
                v >= 100_000_000_000_000L -> v / 1_000 // micros
                v >= 100_000_000_000L -> v // millis
                else -> v * 1_000 // seconds
            }
        }
        raw.toDoubleOrNull()?.let { return (it * 1_000).toLong() }
        return runCatching { Instant.parse(raw).toEpochMilliseconds() }.getOrNull()
    }

    private fun markDisabledSince() {
        // Keep the earliest moment of an unbroken disabled stretch, across launches.
        runCatching {
            if (store.getString(KEY_DISABLED_SINCE) == null) {
                store.putStringDurable(KEY_DISABLED_SINCE, epochMillis().toString())
            }
        }
    }

    fun forceFlush() {
        if (!isEnabled) return
        flushScope.launch {
            runCatching { spanProcessor?.forceFlush() }
            runCatching { logProcessor?.forceFlush() }
        }
        runCatching { metricEmitter.flush() }
        runCatching { pruneOfflineStorage() }
    }

    private fun pruneOfflineStorage() {
        if (!config.offlineBufferEnabled) return
        val dir = offlineDir ?: return
        pruneDirToCap(systemFileSystem(), dir, config.maxOfflineStorageMb.toLong() * 1024L * 1024L)
    }

    fun emitGauge(name: String, value: Double, unit: String, attributes: Map<String, Any> = emptyMap()) {
        if (!isEnabled || !config.enableMetrics || !sessionManager.allowsLogsAndMetrics()) return
        val attrs = LinkedHashMap(attributes)
        attrs[ScoutAttributes.SESSION_ID] = sessionManager.sessionId()
        if (!passesBeforeSend(name, attrs)) return
        metricEmitter.emit(listOf(MetricPoint(name, value, unit, attrs, epochNanos())))
    }

    private fun buildResourceAttrs(platform: Map<String, String>): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        m.putAll(platform)
        m.putAll(config.resourceAttributes)
        m[ScoutResourceAttributes.SCOUT_CORE_VERSION] = ScoutBuildInfo.CORE_VERSION
        config.environment?.let { m[ScoutResourceAttributes.ENVIRONMENT] = it }
        m[ScoutResourceAttributes.SERVICE_VERSION] = config.serviceVersion ?: nativeServiceVersion(platform)
        m.remove(ScoutResourceAttributes.SERVICE_NAME)
        return m
    }

    private fun nativeServiceVersion(platform: Map<String, String>): String {
        val version = platform[ScoutResourceAttributes.APP_VERSION]?.takeIf { it.isNotBlank() }
        val build = platform[ScoutResourceAttributes.APP_BUILD]?.takeIf { it.isNotBlank() }
        return when {
            version != null && build != null -> "$version+$build"
            version != null -> version
            else -> SCOUT_SDK_VERSION
        }
    }

    private fun exportHeaders(): Map<String, String> = config.headers

    private val runtimeAttrs = LinkedHashMap<String, String>()
    private val sessionAttrKeys = HashSet<String>()
    private val vitalStarts = LinkedHashMap<String, Long>()
    private val attrLock = ScoutLock()

    @Volatile
    var dynamicAttributesProvider: (() -> Map<String, Any>)? = null

    @Volatile private var currentRootContext: Context? = null

    private fun commonAttributes(sampled: Boolean): LinkedHashMap<String, Any> {
        val all = LinkedHashMap<String, Any>()
        all[ScoutAttributes.SESSION_ID] = sessionManager.sessionId()
        all[ScoutAttributes.SESSION_TYPE] = "user"
        all[ScoutAttributes.SESSION_SAMPLE_RATE] = config.sessionSampleRate.toString()
        all[ScoutAttributes.SESSION_START_TIME] = sessionManager.startTimeIso()
        sessionManager.previousId()?.let { all[ScoutAttributes.SESSION_PREVIOUS_ID] = it }
        if (!sampled) all[ScoutAttributes.SESSION_SAMPLED] = "false"
        all[ScoutAttributes.SESSION_SAMPLING_SOURCE] = sessionManager.samplingSource().wire
        all[ScoutAttributes.USER_ANONYMOUS_ID] = identity.anonymousId
        identity.userId?.let { all[ScoutAttributes.USER_ID] = it }
        for ((k, v) in identity.userAttributes) all[k] = v
        attrLock.withLock { for ((k, v) in runtimeAttrs) all[k] = v }
        dynamicAttributesProvider?.let { provider ->
            runCatching { provider() }.getOrNull()?.let { for ((k, v) in it) all[k] = v }
        }
        return all
    }

    private fun shouldEmit(name: String, sampled: Boolean): Boolean =
        sampled || (name in ScoutSpans.ERROR_CLASS && config.alwaysCaptureErrors)

    /**
     * Runs [ScoutConfig.beforeSend] on one span, log or metric, which it may
     * edit in place. False drops it. So does a filter that throws: an app bug
     * must not let out data the filter was written to stop. Anything the
     * filter itself sends to Scout (e.g. a log through a helper) is dropped
     * rather than filtered, which would recurse until the stack overflows.
     */
    private fun passesBeforeSend(name: String, attributes: MutableMap<String, Any>): Boolean {
        val filter = config.beforeSend ?: return true
        if (inBeforeSend.get()) {
            if (config.debugLogging) println("SCOUTDBG $name sent from inside beforeSend, dropped")
            return false
        }
        inBeforeSend.set(true)
        return try {
            filter(name, attributes)
        } catch (e: Exception) {
            if (config.debugLogging) println("SCOUTDBG beforeSend threw on $name, dropped: $e")
            false
        } finally {
            inBeforeSend.set(false)
        }
    }

    private val inBeforeSend = ThreadFlag()

    /**
     * A span started now and ended later. Its attributes are held until [end],
     * so `beforeSend` runs once on everything it will be exported with.
     */
    inner class ScoutSpan internal constructor(
        private val span: Span,
        private val sampled: Boolean,
        private val name: String,
        private val startAttributes: Map<String, Any>,
        private val isRoot: Boolean = false,
    ) {
        private val startedInGeneration = generation
        private val endLock = ScoutLock()
        private var ended = false

        val traceparent: String
            get() = "00-${span.spanContext.traceId}-${span.spanContext.spanId}-" + if (sampled) "01" else "00"

        fun end(
            endNanos: Long = epochNanos(),
            attributes: Map<String, Any> = emptyMap(),
            errorMessage: String? = null,
        ) {
            // Started before a disable (or a disable/enable cycle): never exported.
            if (!isEnabled || startedInGeneration != generation) return
            val first = endLock.withLock { !ended.also { ended = true } }
            if (!first) return
            val all = LinkedHashMap(startAttributes).apply { putAll(attributes) }
            // A dropped span is never ended, so it is never exported. Spans
            // parented on it keep its trace.
            if (passesBeforeSend(name, all)) {
                for ((k, v) in all) span.putAny(k, v)
                if (errorMessage != null) span.setStatus(StatusData.Error(errorMessage))
                span.end(endNanos)
            }
            if (isRoot) {
                currentRootContext = null
                clearActiveRoot()
            }
            sessionManager.touch()
        }
    }

    fun beginSpan(
        name: String,
        attributes: Map<String, Any> = emptyMap(),
        startNanos: Long = epochNanos(),
        isClient: Boolean = false,
    ): ScoutSpan? {
        if (!isEnabled) return null
        val sampled = sessionManager.sampled()
        if (!shouldEmit(name, sampled)) return null
        val all = commonAttributes(sampled).apply { putAll(attributes) }
        val span = tracer.startSpan(
            name,
            parentContext = currentRootContext,
            spanKind = if (isClient) SpanKind.CLIENT else SpanKind.INTERNAL,
            startTimestamp = startNanos,
        )
        return ScoutSpan(span, sampled, name, all)
    }

    fun beginScreen(name: String, attributes: Map<String, Any> = emptyMap(), startNanos: Long = epochNanos()): ScoutSpan? {
        if (!isEnabled) return null
        val sampled = sessionManager.sampled()
        if (!shouldEmit(name, sampled)) return null
        val all = commonAttributes(sampled).apply { putAll(attributes) }
        val span = tracer.startSpan(name, parentContext = null, startTimestamp = startNanos)
        currentRootContext = otel.context.root().storeSpan(span)
        // The copy kept on the device in case the app dies on this screen is
        // filtered now, so nothing the filter removes is stored at rest. The
        // live span is filtered again when it ends; only one of them is sent.
        val saved = LinkedHashMap(all)
        if (passesBeforeSend(name, saved)) {
            persistActiveRoot(span.spanContext.traceId, span.spanContext.spanId, name, saved, startNanos)
        } else {
            clearActiveRoot()
        }
        return ScoutSpan(span, sampled, name, all, isRoot = true)
    }

    fun emitSpan(
        name: String,
        attributes: Map<String, Any> = emptyMap(),
        startNanos: Long = epochNanos(),
        endNanos: Long = startNanos,
        status: StatusData = StatusData.Unset,
        kind: SpanKind = SpanKind.INTERNAL,
    ) {
        if (!isEnabled) return
        emitSpanAs(sessionManager.sampled(), name, attributes, startNanos, endNanos, status, kind)
    }

    /** [emitSpan] under the sampling decision [sampled] (another session's, for a dead one). */
    private fun emitSpanAs(
        sampled: Boolean,
        name: String,
        attributes: Map<String, Any>,
        startNanos: Long,
        endNanos: Long,
        status: StatusData,
        kind: SpanKind,
    ) {
        if (!shouldEmit(name, sampled)) return
        val all = commonAttributes(sampled).apply { putAll(attributes) }
        if (!passesBeforeSend(name, all)) return
        val span = tracer.startSpan(name, parentContext = currentRootContext, spanKind = kind, startTimestamp = startNanos) {
            for ((k, v) in all) putAny(k, v)
        }
        span.setStatus(status)
        // Before it ends: from then on, an export may carry it.
        if (replaying.get()) replayEmitting(span.spanContext.spanId)
        span.end(endNanos)
        sessionManager.touch()
    }

    fun setAccount(id: String, name: String? = null) = attrLock.withLock {
        if (id.isNotBlank()) runtimeAttrs["account.id"] = id
        name?.takeIf { it.isNotBlank() }?.let { runtimeAttrs["account.name"] = it }
        Unit
    }
    fun clearAccount() = attrLock.withLock {
        runtimeAttrs.remove("account.id")
        runtimeAttrs.remove("account.name")
        Unit
    }
    fun setFeatureFlag(name: String, value: String) = attrLock.withLock {
        runtimeAttrs["feature_flag.$name"] = value
        Unit
    }
    fun clearFeatureFlags() = attrLock.withLock {
        runtimeAttrs.keys.removeAll { it.startsWith("feature_flag.") }
        Unit
    }

    fun setSessionAttributes(attributes: Map<String, String>) = attrLock.withLock {
        runtimeAttrs.keys.removeAll(sessionAttrKeys)
        sessionAttrKeys.clear()
        for ((k, v) in attributes) {
            runtimeAttrs[k] = v
            sessionAttrKeys.add(k)
        }
    }

    fun clearSessionAttributes() = attrLock.withLock {
        runtimeAttrs.keys.removeAll(sessionAttrKeys)
        sessionAttrKeys.clear()
    }

    fun setUserAttributes(attributes: Map<String, String>) = identity.setUserAttributes(attributes)

    fun setBreadcrumbs(crumbs: List<Pair<String, String>>) {
        if (isEnabled) breadcrumbs.setAll(crumbs)
    }

    @Volatile
    var onBridgeContextChanged: ((io.base14.scout.core.bridge.SessionContext) -> Unit)? = null
        set(value) {
            field = value
            sessionManager.onSessionChanged = { value?.invoke(bridgeContext()) }
        }

    fun bridgeContext(): io.base14.scout.core.bridge.SessionContext = attrLock.withLock {
        val sessionAttrs = LinkedHashMap<String, String>()
        for (k in sessionAttrKeys) runtimeAttrs[k]?.let { sessionAttrs[k] = it }
        io.base14.scout.core.bridge.SessionContext(
            sessionId = sessionManager.sessionId(),
            sessionStartTime = sessionManager.startTimeIso(),
            sampleRate = config.sessionSampleRate.toString(),
            sampled = sessionManager.sampled(),
            samplingSource = sessionManager.samplingSource().wire,
            anonymousId = identity.anonymousId,
            userId = identity.userId,
            userAttributes = LinkedHashMap(identity.userAttributes),
            sessionAttributes = sessionAttrs,
            enabled = isEnabled,
        )
    }

    fun adoptExternalSessionId(
        id: String,
        startIso: String,
        sampled: Boolean,
        samplingSource: String? = null,
    ) = sessionManager.adoptExternal(
        id,
        sampled,
        startIso,
        io.base14.scout.core.session.SamplingSource.fromWire(samplingSource)
            ?: io.base14.scout.core.session.SamplingSource.FALLBACK,
    )

    private val forwardedTracers = LinkedHashMap<String, Tracer>()
    private fun tracerFor(scope: String): Tracer = attrLock.withLock {
        forwardedTracers.getOrPut(scope) { otel.tracerProvider.getTracer(scope, version = SCOUT_SDK_VERSION) }
    }

    fun ingestForwardedSpan(fwd: io.base14.scout.core.bridge.ForwardedSpan) {
        if (!isEnabled) return
        val sampled = sessionManager.sampled()
        if (!shouldEmit(fwd.name, sampled)) return
        val all = commonAttributes(sampled).apply { for ((k, v) in fwd.attributes) put(k, v) }
        if (!passesBeforeSend(fwd.name, all)) return
        val kind = when (fwd.kind) {
            "CLIENT" -> SpanKind.CLIENT
            "SERVER" -> SpanKind.SERVER
            else -> SpanKind.INTERNAL
        }
        val start = fwd.startUnixNano.toLongOrNull() ?: epochNanos()
        val end = fwd.endUnixNano.toLongOrNull() ?: start
        val span = tracerFor(fwd.scope).startSpan(fwd.name, parentContext = currentRootContext, spanKind = kind, startTimestamp = start) {
            for ((k, v) in all) putAny(k, v)
        }
        if (fwd.status.code == "ERROR") span.setStatus(StatusData.Error(fwd.status.message))
        span.end(end)
        sessionManager.touch()
    }

    fun ingestForwardedSpans(payloadJson: String) {
        if (!isEnabled) return
        for (s in io.base14.scout.core.bridge.BridgeCodec.decodeSpans(payloadJson)) {
            runCatching { ingestForwardedSpan(s) }
        }
    }

    fun mergeBreadcrumbs(crumbs: List<io.base14.scout.core.bridge.BridgeBreadcrumb>) {
        if (!isEnabled) return
        val now = isoUtc(epochMillis())
        for (c in crumbs) breadcrumbs.addAt(c.type, c.message, c.time ?: now)
    }

    fun replaceBreadcrumbs(crumbs: List<io.base14.scout.core.bridge.BridgeBreadcrumb>) {
        if (!isEnabled) return
        val now = isoUtc(epochMillis())
        breadcrumbs.replaceAll(crumbs.map { Breadcrumb(it.type, it.message, it.time ?: now) })
    }

    private val forwardedLoggers = LinkedHashMap<String, Logger>()
    private fun loggerFor(scope: String): Logger = attrLock.withLock {
        forwardedLoggers.getOrPut(scope) { otel.loggerProvider.getLogger(scope, version = SCOUT_SDK_VERSION) }
    }

    fun ingestForwardedLogs(payloadJson: String) {
        if (!isEnabled || !config.enableLogging) return
        for (l in io.base14.scout.core.bridge.BridgeCodec.decodeLogs(payloadJson)) {
            runCatching {
                // The forwarding layer (e.g. Flutter in delegated mode) may stamp its
                // own shadow session; this engine owns the session, so its keys win,
                // as they do for bridged spans.
                val all = LinkedHashMap<String, Any>()
                for ((k, v) in l.attributes) if (k !in OWNER_LOG_KEYS) all[k] = v
                all[ScoutAttributes.SESSION_ID] = sessionManager.sessionId()
                all[ScoutAttributes.SESSION_TYPE] = "user"
                all.putAll(logSamplingAttrs())
                all[ScoutAttributes.USER_ANONYMOUS_ID] = identity.anonymousId
                identity.userId?.let { all[ScoutAttributes.USER_ID] = it }
                val record = filterLog(all, l.body, l.severityText, severityFromInt(l.severityNumber)) ?: return@runCatching
                loggerFor(l.scope).emit(
                    body = record.message,
                    severityNumber = record.severity,
                    severityText = record.severityText,
                    attributes = { for ((k, v) in all) putAny(k, v) },
                )
            }
        }
    }

    fun ingestForwardedMetrics(payloadJson: String) {
        if (!isEnabled || !config.enableMetrics) return
        val points =
            io.base14.scout.core.bridge.BridgeCodec.decodeMetrics(payloadJson).mapNotNull { m ->
                val attrs = LinkedHashMap<String, Any>(m.attributes)
                attrs[ScoutAttributes.SESSION_ID] = sessionManager.sessionId()
                if (!passesBeforeSend(m.name, attrs)) return@mapNotNull null
                MetricPoint(m.name, m.value, m.unit, attrs, m.timestampUnixNano?.toLongOrNull() ?: epochNanos())
            }
        if (points.isNotEmpty()) runCatching { metricEmitter.emit(points) }
    }

    private fun severityFromInt(n: Int): SeverityNumber = when {
        n < 9 -> SeverityNumber.DEBUG
        n < 13 -> SeverityNumber.INFO
        n < 17 -> SeverityNumber.WARN
        else -> SeverityNumber.ERROR
    }

    fun addTiming(name: String) = emitSpan("custom_timing", mapOf("timing.name" to name))

    fun startVital(name: String) {
        if (!isEnabled) return
        attrLock.withLock { vitalStarts[name] = epochNanos() }
    }

    fun endVital(name: String, description: String? = null) {
        val start = attrLock.withLock { vitalStarts.remove(name) } ?: return
        val end = epochNanos()
        val durMs = (end - start) / 1_000_000.0
        val attrs = mutableMapOf<String, Any>(
            ScoutAttributes.VITAL_NAME to name,
            ScoutAttributes.VITAL_DURATION to (durMs / 1000.0).toString(),
            ScoutAttributes.VITAL_DURATION_MS to durMs.toLong(),
        )
        description?.let { attrs["vital.description"] = it }
        emitSpan(ScoutSpans.APP_VITAL, attrs, startNanos = start, endNanos = end)
    }

    fun recordOperationStep(name: String, step: String, key: String? = null, failureReason: String? = null) {
        val attrs = mutableMapOf<String, Any>("operation.name" to name, "operation.step_type" to step)
        key?.let { attrs["operation.key"] = it }
        failureReason?.let { attrs["operation.failure_reason"] = it }
        emitSpan("operation_step", attrs)
    }

    /** Manually record how long a screen took to load (e.g. navigation → first content). */
    fun recordScreenLoad(name: String, durationMs: Long) {
        val end = epochNanos()
        emitSpan(
            ScoutSpans.SCREEN_LOAD,
            mapOf(
                ScoutAttributes.SCREEN_NAME to name,
                ScoutAttributes.SCREEN_LOAD_TIME to (durationMs / 1000.0).toString(),
            ),
            startNanos = end - durationMs * 1_000_000L,
            endNanos = end,
        )
    }

    /** Manually record how long the user spent on a screen/view (dwell time). */
    fun recordViewSession(name: String, durationMs: Long) {
        val end = epochNanos()
        emitSpan(
            ScoutSpans.VIEW_SESSION,
            mapOf(
                ScoutAttributes.SCREEN_NAME to name,
                ScoutAttributes.VIEW_TIME_SPENT to (durationMs / 1000.0).toString(),
            ),
            startNanos = end - durationMs * 1_000_000L,
            endNanos = end,
        )
    }

    /** Manually record a custom span of a given duration with arbitrary attributes. */
    fun recordSpan(name: String, durationMs: Long, attributes: Map<String, Any> = emptyMap()) {
        val end = epochNanos()
        emitSpan(name, attributes, startNanos = end - durationMs * 1_000_000L, endNanos = end)
    }

    private val crashJson = Json { ignoreUnknownKeys = true }

    /** Kept for compatibility: still counted, no longer used to drop exit-info copies. */
    @Deprecated("Crashes already reported are recognised by their time (markCrashReported / crashAlreadyReported).")
    @Volatile
    var nativeCrashesCapturedThisLaunch: Int = 0

    private val initEpochMillis = epochMillis()

    fun msSinceInit(): Long = epochMillis() - initEpochMillis

    fun sessionIdentityAttrs(): Map<String, Any> = mapOf(
        ScoutAttributes.SESSION_ID to sessionManager.sessionId(),
        ScoutAttributes.SESSION_START_TIME to sessionManager.startTimeIso(),
        ScoutAttributes.SESSION_SAMPLE_RATE to config.sessionSampleRate.toString(),
        ScoutAttributes.SESSION_SAMPLING_SOURCE to sessionManager.samplingSource().wire,
    )

    fun lastPersistedSessionAttrs(): Map<String, Any>? = runCatching {
        val raw = store.getString(KEY_ACTIVE_ROOT) ?: return null
        val snap = crashJson.decodeFromString(RootSnapshot.serializer(), raw)
        val out = LinkedHashMap<String, Any>()
        snap.attrs[ScoutAttributes.SESSION_ID]?.let { out[ScoutAttributes.SESSION_ID] = it }
        snap.attrs[ScoutAttributes.SESSION_START_TIME]?.let { out[ScoutAttributes.SESSION_START_TIME] = it }
        snap.attrs[ScoutAttributes.SESSION_SAMPLE_RATE]?.let { out[ScoutAttributes.SESSION_SAMPLE_RATE] = it }
        out.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private val pendingCrashDir: Path? = cacheDir?.div("scout_pending_crash")

    private val reportedCrashesFile: Path? = cacheDir?.div("scout_reported_crashes")

    fun markCrashReported(epochMillis: Long) {
        noteDeathReported(epochMillis)
        val f = reportedCrashesFile ?: return
        val dir = cacheDir ?: return
        runCatching {
            val entries = (readReportedCrashes() + epochMillis).takeLast(REPORTED_CRASH_LIMIT)
            val bytes = entries.joinToString("\n").encodeToByteArray()
            val tmp = dir / "${randomUuidString()}.reported.tmp"
            val handle = systemFileSystem().openReadWrite(tmp)
            try {
                handle.write(0L, bytes, 0, bytes.size)
                handle.flush()
            } finally {
                handle.close()
            }
            systemFileSystem().atomicMove(tmp, f)
        }
    }

    fun crashAlreadyReported(epochMillis: Long, toleranceMs: Long): Boolean =
        readReportedCrashes().any { it - epochMillis in -toleranceMs until toleranceMs }

    private fun readReportedCrashes(): List<Long> {
        val f = reportedCrashesFile ?: return emptyList()
        return runCatching {
            if (!systemFileSystem().exists(f)) {
                emptyList()
            } else {
                systemFileSystem().read(f) { readUtf8() }
                    .lineSequence().mapNotNull { it.trim().toLongOrNull() }.toList()
            }
        }.getOrDefault(emptyList())
    }

    fun persistCrash(attributes: Map<String, Any>) {
        // A crash while disabled is never reported, not even on a later enabled launch.
        if (!isEnabled) return
        // The report's id, kept with it: a report sent again (see [replaySaved]) keeps its id.
        val name = randomUuidString()
        val obj = buildJsonObject {
            for ((k, v) in attributes) put(k, v.toString())
            put(KEY_CRASH_EPOCH_MILLIS, epochMillis().toString())
            put(KEY_CRASH_REPORT_ID, name)
        }
        val payload = obj.toString()
        val dir = pendingCrashDir
        if (dir != null) {
            val written = runCatching {
                systemFileSystem().createDirectories(dir)
                val tmp = dir / "$name.tmp"
                val bytes = payload.encodeToByteArray()
                val handle = systemFileSystem().openReadWrite(tmp)
                try {
                    handle.write(0L, bytes, 0, bytes.size)
                    handle.flush()
                } finally {
                    handle.close()
                }
                systemFileSystem().atomicMove(tmp, dir / "$name.json")
            }.isSuccess
            if (written) return
        }
        store.putStringDurable(KEY_PENDING_CRASH, payload)
    }

    /** Replays crashes persisted by an earlier enabled run. While disabled they are kept for later. */
    fun replayPendingCrash() {
        replayPendingCrashes()
    }

    /**
     * As [replayPendingCrash]; how many crash reports it found to replay. Each report stays on
     * disk until its export succeeds ([replaySaved]), so a launch that dies first leaves it to
     * the next. A report this process already replayed isn't replayed again.
     */
    fun replayPendingCrashes(): Int {
        if (!isEnabled) return 0
        val found = ArrayList<Triple<String, String?, () -> Unit>>()
        store.getString(KEY_PENDING_CRASH)?.let { raw ->
            if (replayedPayloads.add(KEY_PENDING_CRASH + raw)) {
                // Only this payload: a crash saved under the key since is another report.
                found.add(Triple(raw, null) { if (store.getString(KEY_PENDING_CRASH) == raw) store.removeDurable(KEY_PENDING_CRASH) })
            }
        }
        pendingCrashDir?.let { dir ->
            runCatching {
                for (f in systemFileSystem().list(dir)) {
                    if (!f.name.endsWith(".json") || !replayedPayloads.add(f.toString())) continue
                    val delete = {
                        runCatching { systemFileSystem().delete(f) }
                        Unit
                    }
                    val raw = runCatching { systemFileSystem().read(f) { readUtf8() } }.getOrNull()
                    if (raw.isNullOrBlank()) delete() else found.add(Triple(raw, f.name.removeSuffix(".json"), delete))
                }
            }
        }
        for ((raw, fileId, delete) in found) replaySaved(emit = { replayCrashPayload(raw, fileId) }, delete = delete)
        return found.size
    }

    /** Saved reports read by this process (store key + payload, or file path), so it sends each once. */
    private val replayedPayloads = HashSet<String>()

    private fun replayCrashPayload(raw: String, fileId: String?) {
        val obj = runCatching { crashJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val attrs = LinkedHashMap<String, Any>()
        var persistMillis: Long? = null
        var reportId: String? = null
        for ((k, v) in obj) {
            when (k) {
                KEY_CRASH_EPOCH_MILLIS -> persistMillis = v.jsonPrimitive.content.toLongOrNull()
                KEY_CRASH_REPORT_ID -> reportId = v.jsonPrimitive.content.takeIf { it.isNotBlank() }
                else -> attrs[k] = v.jsonPrimitive.content
            }
        }
        if (persistMillis?.let(::occurredWhileDisabled) == true) return
        val type = attrs[ScoutAttributes.ERROR_TYPE]?.toString()
        val message = attrs[ScoutAttributes.ERROR_MESSAGE]?.toString()
        // Saved before reports carried an id: the file's name, a UUID made when it was saved.
        val id = reportId ?: fileId ?: randomUuidString()
        attrs[ScoutAttributes.ERROR_ID] = id
        attrs[CRASH_REPORT_ID] = id
        attrs[ScoutAttributes.ERROR_HANDLED] = "false"
        attrs[ScoutAttributes.ERROR_HANDLING] = "unhandled"
        attrs[ScoutAttributes.ERROR_SOURCE_TYPE] = "android"
        // A native_crash in the shape scout-flutter and scout-react report a JVM crash in, so
        // the RUM crash view opens it and offers ProGuard symbolication of its stack.
        attrs[ScoutAttributes.CRASH_TYPE] = "jvm_exception"
        val crashType = type ?: "Throwable"
        attrs[ScoutAttributes.CRASH_REASON] =
            if (message.isNullOrBlank() || message == crashType) crashType else "$crashType: $message"
        attrs[ScoutAttributes.ERROR_STACK_TRACE]?.let { attrs[ScoutAttributes.CRASH_STACK_TRACE] = it }
        attrs[ScoutAttributes.CRASH_LAST_SCREEN]?.let { attrs[ScoutAttributes.SCREEN_NAME] = it }
        val statusMessage = message?.takeIf { it.isNotBlank() } ?: type ?: "app crash"
        emitSpan(ScoutSpans.NATIVE_CRASH, attrs, status = StatusData.Error(statusMessage))
        persistMillis?.let { markCrashReported(it) }
    }

    /** A saved report being replayed: its spans not yet exported, and how to delete its copy. */
    private class Replay(val delete: () -> Unit) {
        val unconfirmed = HashSet<String>()
        var emitted = false
        var registered = false
        var failed = false
    }

    private val replayLock = ScoutLock()

    /** One replay emits at a time, so [replayEmitting] knows whose span it is. */
    private val replayEmitLock = ScoutLock()
    private val replaying = ThreadFlag()
    private var currentReplay: Replay? = null

    /** The spans of replays not yet exported, by span id. */
    private val replaysBySpan = HashMap<String, Replay>()

    /**
     * Replays one report an earlier process saved, such as the crash it died in. [emit] sends it
     * and [delete] removes the saved copy, once every span [emit] sent has been exported (any
     * export: the periodic one or a flush). A launch that dies before then leaves the report for
     * the next launch, which sends it again: the report should carry an id that stays the same,
     * so a copy whose export went out just before the process died can be told from a second
     * crash. After a failed export it is kept for the next launch too, unless the offline buffer
     * holds the spans for a retry. A report [emit] doesn't send (sampled out, dropped by
     * `beforeSend`, from a disabled stretch) is deleted now. True when it was sent.
     */
    @HiddenFromObjC
    fun replaySaved(
        emit: () -> Unit,
        delete: () -> Unit,
    ): Boolean {
        val replay = Replay(delete)
        replayEmitLock.withLock {
            currentReplay = replay
            replaying.set(true)
            try {
                runCatching { emit() }
            } finally {
                replaying.set(false)
                currentReplay = null
            }
        }
        val deleteNow = replayLock.withLock {
            replay.registered = true
            !replay.emitted || (replay.unconfirmed.isEmpty() && !replay.failed)
        }
        if (deleteNow) runCatching { delete() }
        return replay.emitted
    }

    private fun replayEmitting(spanId: String) {
        val replay = currentReplay ?: return
        replayLock.withLock {
            replay.emitted = true
            replay.unconfirmed.add(spanId)
            replaysBySpan[spanId] = replay
        }
    }

    /** Told by the span exporter about each upload. */
    private fun replaySpansExported(
        spans: List<SpanData>,
        ok: Boolean,
    ) {
        val done = ArrayList<Replay>()
        replayLock.withLock {
            if (replaysBySpan.isEmpty()) return@withLock
            for (span in spans) {
                val replay = replaysBySpan.remove(span.spanContext.spanId) ?: continue
                replay.unconfirmed.remove(span.spanContext.spanId)
                // With the offline buffer a failed upload stays on disk and is retried.
                if (!ok && !offlineBuffered) replay.failed = true
                if (replay.registered && replay.unconfirmed.isEmpty() && !replay.failed) done.add(replay)
            }
        }
        for (replay in done) runCatching { replay.delete() }
    }

    /**
     * What a saved report takes from the process before this one (its screen, breadcrumbs and
     * session) when it is first replayed, kept under [reportId] until [forgetReplayContext]. A
     * later launch that sends the report again ([replaySaved]) sends the same: by then the
     * process before it is another one.
     */
    @HiddenFromObjC
    fun replayContext(
        reportId: String,
        compute: () -> Map<String, String>,
    ): Map<String, String> =
        replayLock.withLock {
            val all = readReplayContexts()
            all[reportId] ?: compute().also { context ->
                all[reportId] = context
                // The oldest first: a report whose copy is gone some other way doesn't keep its context forever.
                val kept = all.entries.toList().takeLast(REPLAY_CONTEXT_LIMIT)
                runCatching { store.putStringDurable(KEY_REPLAY_CONTEXTS, encodeReplayContexts(kept)) }
            }
        }

    /** The report's saved copy is gone: its [replayContext] goes too. */
    @HiddenFromObjC
    fun forgetReplayContext(reportId: String) {
        replayLock.withLock {
            val all = readReplayContexts()
            if (all.remove(reportId) == null) return@withLock
            runCatching {
                if (all.isEmpty()) {
                    store.removeDurable(KEY_REPLAY_CONTEXTS)
                } else {
                    store.putStringDurable(KEY_REPLAY_CONTEXTS, encodeReplayContexts(all.entries))
                }
            }
        }
    }

    private fun readReplayContexts(): LinkedHashMap<String, Map<String, String>> {
        val out = LinkedHashMap<String, Map<String, String>>()
        val raw = store.getString(KEY_REPLAY_CONTEXTS) ?: return out
        runCatching {
            for ((id, v) in crashJson.parseToJsonElement(raw).jsonObject) {
                out[id] = v.jsonObject.mapValues { it.value.jsonPrimitive.content }
            }
        }
        return out
    }

    private fun encodeReplayContexts(entries: Collection<Map.Entry<String, Map<String, String>>>): String =
        buildJsonObject {
            for ((id, context) in entries) {
                put(id, buildJsonObject { for ((k, v) in context) put(k, v) })
            }
        }.toString()

    @Serializable
    private data class RootSnapshot(
        val traceId: String,
        val spanId: String,
        val name: String,
        val startNanos: Long,
        val attrs: Map<String, String>,
    )

    private fun persistActiveRoot(traceId: String, spanId: String, name: String, attrs: Map<String, Any>, startNanos: Long) {
        runCatching {
            val snap = RootSnapshot(traceId, spanId, name, startNanos, attrs.mapValues { it.value.toString() })
            store.putString(KEY_ACTIVE_ROOT, crashJson.encodeToString(RootSnapshot.serializer(), snap))
        }
    }

    private fun clearActiveRoot() {
        runCatching { store.remove(KEY_ACTIVE_ROOT) }
    }

    fun lastPersistedScreenName(): String? = runCatching {
        val raw = store.getString(KEY_ACTIVE_ROOT) ?: return null
        val snap = crashJson.decodeFromString(RootSnapshot.serializer(), raw)
        snap.attrs[ScoutAttributes.SCREEN_NAME]?.takeIf { it.isNotBlank() } ?: snap.name
    }.getOrNull()

    fun resurrectRootSpan() {
        if (!isEnabled) return
        val raw = store.getString(KEY_ACTIVE_ROOT) ?: return
        store.remove(KEY_ACTIVE_ROOT)
        val snap = runCatching { crashJson.decodeFromString(RootSnapshot.serializer(), raw) }.getOrNull() ?: return
        // Already filtered when it was saved (see beginScreen).
        val body = OtlpJsonSerializer.serializeRaw(
            resourceAttrs = resourceAttrs + (ScoutResourceAttributes.SERVICE_NAME to config.serviceName),
            scopeName = SCOUT_SCOPE_NAME,
            scopeVersion = SCOUT_SDK_VERSION,
            traceId = snap.traceId,
            spanId = snap.spanId,
            name = snap.name,
            // The app ended while on this screen (a kill, a crash, swiped away): the screen view
            // ended, it didn't fail, so its status stays unset. The crash, if any, is its own span.
            attributes = snap.attrs + ("scout.resurrected" to "true") +
                ("scout.end_reason" to "app terminated while on screen"),
            startNanos = snap.startNanos,
            endNanos = epochNanos(),
            statusMessage = null,
        )
        resurrector.post(body)
    }

    fun log(level: ScoutLogLevel, message: String, attributes: Map<String, Any> = emptyMap()) {
        if (!isEnabled || !config.enableLogging) return
        val severity = when (level) {
            ScoutLogLevel.DEBUG -> SeverityNumber.DEBUG
            ScoutLogLevel.INFO -> SeverityNumber.INFO
            ScoutLogLevel.WARNING -> SeverityNumber.WARN
            ScoutLogLevel.ERROR -> SeverityNumber.ERROR
        }
        val all = LinkedHashMap<String, Any>()
        all[ScoutAttributes.SESSION_ID] = sessionManager.sessionId()
        all[ScoutAttributes.SESSION_TYPE] = "user"
        all.putAll(logSamplingAttrs())
        all[ScoutAttributes.USER_ANONYMOUS_ID] = identity.anonymousId
        identity.userId?.let { all[ScoutAttributes.USER_ID] = it }
        all.putAll(attributes)
        val record = filterLog(all, message, level.name, severity) ?: return
        logger.emit(
            body = record.message,
            severityNumber = record.severity,
            severityText = record.severityText,
            attributes = { for ((k, v) in all) putAny(k, v) },
        )
    }

    /** A log's message and severity as `beforeSend` left them. */
    private class FilteredLog(val message: String, val severityText: String, val severity: SeverityNumber)

    /**
     * Runs `beforeSend` on a log, named [ScoutBeforeSend.LOG], with its message
     * and severity in [attributes] so they can be edited too. They are taken
     * out again before export. Null when the log is dropped.
     */
    private fun filterLog(
        attributes: MutableMap<String, Any>,
        message: String,
        severityText: String,
        severity: SeverityNumber,
    ): FilteredLog? {
        if (config.beforeSend == null) return FilteredLog(message, severityText, severity)
        attributes[ScoutBeforeSend.LOG_MESSAGE] = message
        attributes[ScoutBeforeSend.LOG_SEVERITY] = severityText
        if (!passesBeforeSend(ScoutBeforeSend.LOG, attributes)) return null
        val editedMessage = attributes.remove(ScoutBeforeSend.LOG_MESSAGE)?.toString() ?: ""
        val editedText = attributes.remove(ScoutBeforeSend.LOG_SEVERITY)?.toString()
        val editedSeverity = editedText?.let(::severityFromText) ?: return FilteredLog(editedMessage, severityText, severity)
        return FilteredLog(editedMessage, editedText, editedSeverity)
    }

    private fun severityFromText(text: String): SeverityNumber? = when (text.uppercase()) {
        "DEBUG" -> SeverityNumber.DEBUG
        "INFO" -> SeverityNumber.INFO
        "WARN", "WARNING" -> SeverityNumber.WARN
        "ERROR" -> SeverityNumber.ERROR
        else -> null
    }

    fun emit(
        name: String,
        attributes: Map<String, Any> = emptyMap(),
        startNanos: Long = epochNanos(),
        endNanos: Long = startNanos,
        errorMessage: String? = null,
        isClient: Boolean = false,
    ) {
        emitSpan(
            name = name,
            attributes = attributes,
            startNanos = startNanos,
            endNanos = endNanos,
            status = if (errorMessage != null) StatusData.Error(errorMessage) else StatusData.Unset,
            kind = if (isClient) SpanKind.CLIENT else SpanKind.INTERNAL,
        )
    }

    fun logEvent(name: String, attributes: Map<String, Any> = emptyMap()) = emitSpan(name, attributes)

    fun setUser(id: String?, attributes: Map<String, String> = emptyMap()) {
        val previous = identity.userId
        identity.setUser(id, attributes)
        rotateIfUserChanged(previous, identity.userId)
    }

    fun clearUser() {
        val previous = identity.userId
        identity.clearUser()
        sessionManager.userSampling.set(null)
        rotateIfUserChanged(previous, null)
    }

    /**
     * Per-user sampling from the app (e.g. its remote config). Applies from the
     * next session start, never to the current session. `null` clears it and
     * falls back to `sessionSampleRate`.
     */
    fun setUserSampling(value: Boolean?) {
        sessionManager.userSampling.set(value)
        if (config.debugLogging) println("SCOUTDBG userSampling=$value (applies at next session start)")
    }

    private fun rotateIfUserChanged(previous: String?, next: String?) {
        val rotate = io.base14.scout.core.session.shouldRotateOnIdentityChange(
            previousUserId = previous,
            newUserId = next,
            currentSource = sessionManager.samplingSource(),
            pending = sessionManager.userSampling.pending,
        )
        if (rotate) sessionManager.rotate()
    }

    private fun logSamplingAttrs(): Map<String, String> {
        val out = LinkedHashMap<String, String>(2)
        if (!sessionManager.sampled()) out[ScoutAttributes.SESSION_SAMPLED] = "false"
        out[ScoutAttributes.SESSION_SAMPLING_SOURCE] = sessionManager.samplingSource().wire
        return out
    }
    fun addBreadcrumb(type: String, message: String) {
        if (isEnabled) breadcrumbs.add(type, message)
    }

    /**
     * The current session id. While disabled this is the last (ended) session's
     * id, or "" if there never was one; it is never exported. Platform getters
     * with a nullable type return null instead.
     */
    val sessionId: String get() = sessionManager.sessionId()
    val anonymousId: String get() = identity.anonymousId
    val userId: String? get() = identity.userId

    private companion object {
        const val KEY_PENDING_CRASH = "scout.pending_crash"
        const val KEY_IN_PROCESS_CRASHES = "scout.ios.in_process_crashes"
        const val KEY_IN_PROCESS_HANGS = "scout.in_process_hangs"
        const val KEY_FOREGROUND_SINCE = "scout.foreground_since"
        const val KEY_UNCLEAN_EXIT_REPORTED_SESSION = "scout.unclean_exit.reported_session"

        /** A crash report's time and the foreground marker's come from the same wall clock. */
        const val DEATH_CLOCK_SLACK_MS = 1_000L

        /** `crash.session_source`: the session recorded as running when it happened. */
        const val SESSION_AT_CRASH = "crash_time"

        /** `crash.session_source`: no recorded session covers it; the delivering one is used. */
        const val SESSION_AT_DELIVERY = "delivery"

        /** MetricKit payload windows wider than this don't say closely enough when it happened. */
        const val MAX_SESSION_WINDOW_MS = 5L * 60_000
        const val KEY_ACTIVE_ROOT = "scout.active_root"
        const val KEY_CRASH_EPOCH_MILLIS = "scout.crash_epoch_millis"
        const val KEY_CRASH_REPORT_ID = "scout.crash_report_id"

        /** As the NDK and KSCrash reports carry it. */
        const val CRASH_REPORT_ID = "crash.report_id"
        const val KEY_REPLAY_CONTEXTS = "scout.replay_contexts"
        const val REPLAY_CONTEXT_LIMIT = 20
        const val REPORTED_CRASH_LIMIT = 50
        const val KEY_DISABLED_SINCE = "scout.disabled_since"

        /** Session and identity keys a forwarded log may not override. */
        val OWNER_LOG_KEYS = setOf(
            ScoutAttributes.SESSION_ID,
            ScoutAttributes.SESSION_TYPE,
            ScoutAttributes.SESSION_SAMPLED,
            ScoutAttributes.SESSION_SAMPLING_SOURCE,
            ScoutAttributes.USER_ANONYMOUS_ID,
        )
    }
}
