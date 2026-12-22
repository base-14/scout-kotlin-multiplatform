package io.base14.scout.ios

import io.base14.scout.core.MetricKitCrashes
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.kscrash.KSCrash
import io.base14.scout.kscrash.KSCrashConfiguration
import io.base14.scout.kscrash.KSCrashMonitorTypeApplicationState
import io.base14.scout.kscrash.KSCrashMonitorTypeCPPException
import io.base14.scout.kscrash.KSCrashMonitorTypeMachException
import io.base14.scout.kscrash.KSCrashMonitorTypeMainThreadDeadlock
import io.base14.scout.kscrash.KSCrashMonitorTypeNSException
import io.base14.scout.kscrash.KSCrashMonitorTypeSignal
import io.base14.scout.kscrash.KSCrashMonitorTypeSystem
import io.base14.scout.kscrash.KSCrashMonitorTypeUserReported
import io.base14.scout.kscrash.KSCrashReportStore
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import platform.Foundation.NSJSONSerialization
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create

/**
 * KSCrash-backed crash reporting living inside the Kotlin engine, so KMP apps get crash
 * capture from the single common `Scout.initialize` call. `install()` arms the handlers;
 * `drainPending()` reads reports captured on the previous run, flattens them into
 * `crash.*` attributes, and emits one `native_crash` through the engine.
 * Port of ScoutKit's `ScoutCrashReporter`.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal object IosCrashReporter {
    private val FATAL_TYPES = setOf("mach", "signal", "nsexception", "cpp_exception")
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        val config = KSCrashConfiguration()
        config.monitors =
            KSCrashMonitorTypeMachException or KSCrashMonitorTypeSignal or
            KSCrashMonitorTypeCPPException or KSCrashMonitorTypeNSException or
            KSCrashMonitorTypeMainThreadDeadlock or KSCrashMonitorTypeUserReported or
            KSCrashMonitorTypeSystem or KSCrashMonitorTypeApplicationState
        KSCrash.sharedInstance.installWithConfiguration(config, null)
    }

    /**
     * Each report stays in KSCrash's store until a flush confirms its export
     * ([ScoutCore.replaySaved]), so a launch that dies first leaves it for the next, which sends
     * it again under the same crash.report_id (KSCrash's id).
     */
    fun drainPending() {
        val store = KSCrashReportStore.defaultStoreWithError(null) ?: return
        val ids = store.reportIDs
        if (ids.isEmpty()) return
        var reported = 0
        for (id in ids) {
            val reportId = (id as? platform.Foundation.NSNumber)?.longLongValue ?: continue
            val parsed =
                store.reportForID(reportId)?.value
                    ?.let(::nsDictToJson)
                    ?.let(::parseReport)
            // Unreadable, or captured while RUM was disabled: never reported.
            if (parsed == null || ScoutEngine.crashReportOccurredWhileDisabled(parsed["crash_timestamp"])) {
                store.deleteReportWithID(reportId)
                continue
            }
            val attrs = LinkedHashMap<String, String>()
            for ((key, value) in parsed) {
                if (key == LEGACY_REASON || key == LEGACY_MACH_CODE_NAME) continue
                val mapped = if (key.startsWith("crash_")) "crash." + key.removePrefix("crash_") else key
                attrs[mapped] = value
            }
            // The app_crash sibling exactly as earlier releases sent it, for their filters and
            // dashboards; the RUM UI counts the native_crash only.
            val sibling = legacySibling(attrs, parsed)
            attrs.getOrPut("error.message") { attrs["crash.reason"] ?: "native crash" }
            attrs.getOrPut("error.type") {
                attrs["crash.nsexception_name"] ?: attrs["crash.mach_exception"] ?: attrs["crash.signal"] ?: attrs["crash.type"] ?: "crash"
            }
            // The error.* fields of the sibling also ride on native_crash.
            attrs[ScoutAttributes.ERROR_ID] = randomUuidString()
            attrs[ScoutAttributes.ERROR_HANDLED] = "false"
            attrs[ScoutAttributes.ERROR_HANDLING] = "unhandled"
            attrs[ScoutAttributes.ERROR_SOURCE_TYPE] = "ios"
            // The last run's screen and breadcrumbs (with several pending reports, the older ones
            // get them too), kept from when the report was first sent.
            val contextId = "kscrash." + (attrs["crash.report_id"] ?: reportId.toString())
            val context = ScoutEngine.crashReplayContext(contextId)
            context[ScoutAttributes.CRASH_LAST_SCREEN]?.let { attrs[ScoutAttributes.CRASH_LAST_SCREEN] = it }
            val sent =
                ScoutEngine.replaySavedCrash(
                    emit = {
                        ScoutEngine.reportNativeCrash(attrs, ScoutEngine.crashTimeSessionAttrs(parsed["crash_timestamp"]), null, context)
                        if (ScoutEngine.emitsAppCrashSibling()) {
                            sibling[ScoutAttributes.CRASH_LEGACY_SIBLING] = "true"
                            ScoutEngine.emitAppCrashSibling(sibling, context)
                        }
                    },
                    delete = {
                        store.deleteReportWithID(reportId)
                        ScoutEngine.forgetCrashReplayContext(contextId)
                    },
                )
            if (sent) reported++
            // MetricKit reports a fatal crash again on a later launch; remembered so that copy is
            // dropped. User-reported and deadlock reports don't end the process, so MetricKit has none.
            if (attrs["crash.type"] in FATAL_TYPES) {
                val signal =
                    attrs["crash.signal_number"]?.toIntOrNull()
                        ?: if (attrs["crash.nsexception_name"] != null) MetricKitCrashes.ABORT_SIGNAL else null
                ScoutEngine.recordInProcessCrash(parsed["crash_timestamp"], attrs["crash.bundle_version"], signal)
            }
        }
        // Sent at once rather than at the next export (30 s by default), which a relaunched app
        // that dies again soon never reaches. The flush deletes the reports it confirms.
        if (reported > 0) ScoutEngine.flushNow()
    }

    /**
     * The `app_crash` sibling's attributes as releases before readable crash titles sent them:
     * their reason precedence (Mach exception first), error.type chain and KSCrash's own Mach code
     * name, without the attributes added since.
     */
    internal fun legacySibling(
        attrs: Map<String, String>,
        parsed: Map<String, String>,
    ): LinkedHashMap<String, String> {
        val sibling = LinkedHashMap(attrs)
        sibling.remove("crash.info_message")
        sibling.remove("crash.exception_reason")
        val reason = parsed[LEGACY_REASON] ?: "Unknown"
        sibling["crash.reason"] = reason
        val codeName = parsed[LEGACY_MACH_CODE_NAME]
        if (codeName != null) sibling["crash.mach_code_name"] = codeName else sibling.remove("crash.mach_code_name")
        sibling["error.message"] = reason
        sibling["error.type"] = sibling["crash.mach_exception"] ?: sibling["crash.signal"] ?: sibling["crash.type"] ?: "crash"
        return sibling
    }

    private const val LEGACY_REASON = "legacy_reason"
    private const val LEGACY_MACH_CODE_NAME = "legacy_mach_code_name"

    private fun nsDictToJson(dict: Any): JsonObject? {
        val data = NSJSONSerialization.dataWithJSONObject(dict, 0u, null) ?: return null
        val str = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString() ?: return null
        return runCatching { Json.parseToJsonElement(str) as? JsonObject }.getOrNull()
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.prim(key: String): String? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.content.takeIf { it.isNotEmpty() }
    }

    private fun MutableMap<String, String>.put(key: String, source: JsonObject?, field: String) {
        source?.prim(field)?.let { this[key] = it }
    }

    internal fun parseReport(report: JsonObject): Map<String, String>? {
        val out = LinkedHashMap<String, String>()

        report.obj("report")?.let { info ->
            out.put("crash_timestamp", info, "timestamp")
            out.put("crash_report_id", info, "id")
            out.put("crash_report_type", info, "type")
            out.put("crash_report_version", info, "version")
        }

        report.obj("system")?.let { system ->
            out.put("crash_os_name", system, "system_name")
            out.put("crash_os_version", system, "system_version")
            out.put("crash_os_build", system, "os_version")
            out.put("crash_kernel_version", system, "kernel_version")
            out.put("crash_boot_time", system, "boot_time")
            out.put("crash_app_start_time", system, "app_start_time")
            out.put("crash_time_zone", system, "time_zone")
            out.put("crash_device_model", system, "model")
            out.put("crash_machine", system, "machine")
            out.put("crash_cpu_arch", system, "cpu_arch")
            out.put("crash_cpu_type", system, "cpu_type")
            out.put("crash_cpu_subtype", system, "cpu_subtype")
            out.put("crash_app_name", system, "CFBundleName")
            out.put("crash_app_executable", system, "CFBundleExecutable")
            out.put("crash_bundle_id", system, "CFBundleIdentifier")
            out.put("crash_app_version", system, "CFBundleShortVersionString")
            out.put("crash_bundle_version", system, "CFBundleVersion")
            out.put("crash_process_name", system, "process_name")
            out.put("crash_pid", system, "process_id")
            system.obj("memory")?.let { memory ->
                out.put("crash_memory_size_bytes", memory, "size")
                out.put("crash_memory_free_bytes", memory, "free")
                out.put("crash_memory_usable_bytes", memory, "usable")
            }
            system.obj("app_memory")?.let { appMem ->
                out.put("crash_memory_footprint", appMem, "memory_footprint")
                out.put("crash_memory_remaining", appMem, "memory_remaining")
                out.put("crash_memory_pressure", appMem, "memory_pressure")
                out.put("crash_memory_level", appMem, "memory_level")
                out.put("crash_memory_limit", appMem, "memory_limit")
            }
            (system["jailbroken"] as? JsonPrimitive)?.booleanOrNull?.let { out["crash_jailbroken"] = it.toString() }
            system.obj("application_stats")?.let { stats ->
                out.put("crash_app_active_time_secs", stats, "active_time_since_launch")
                out.put("crash_app_background_time_secs", stats, "background_time_since_launch")
                out.put("crash_app_launches_since_last_crash", stats, "launches_since_last_crash")
                out.put("crash_app_sessions_since_launch", stats, "sessions_since_launch")
            }
        }

        val crash = report.obj("crash")
        val error = crash?.obj("error")
        out.put("crash_type", error, "type")
        out.put("crash_diagnosis", crash, "diagnosis")

        error?.obj("mach")?.let { mach ->
            mach.prim("exception_name")?.let { out["crash_mach_exception"] = it }
            out.put("crash_mach_code", mach, "code")
            KsCrashFields.machCodeName(
                mach.prim("exception_name"),
                mach.prim("code"),
                mach.prim("code_name"),
                out["crash_cpu_arch"],
            )?.let { out["crash_mach_code_name"] = it }
            mach.prim("code_name")?.let { out[LEGACY_MACH_CODE_NAME] = it }
            out.put("crash_mach_subcode", mach, "subcode")
        }
        error?.obj("signal")?.let { signal ->
            signal.prim("name")?.let { out["crash_signal"] = it }
            out.put("crash_signal_code", signal, "code")
            out.put("crash_signal_code_name", signal, "code_name")
            out.put("crash_signal_number", signal, "signal")
        }
        error?.obj("nsexception")?.let { nsex -> out.put("crash_nsexception_name", nsex, "name") }
        out.put("crash_fault_address", error, "address")
        out.put("crash_crashing_thread_index", crash, "crashed_thread")
        // Raw texts, as the app wrote them; crash_reason is their normalised form.
        val infoMessage = KsCrashFields.crashInfoMessage(report.arr("binary_images"))
        infoMessage?.let { out["crash_info_message"] = it }
        val exceptionReason = error?.prim("reason") ?: error?.obj("nsexception")?.prim("reason")
        exceptionReason?.let { out["crash_exception_reason"] = it }
        out["crash_reason"] =
            KsCrashFields.reason(
                exceptionName = error?.obj("nsexception")?.prim("name") ?: error?.obj("cpp_exception")?.prim("name"),
                exceptionReason = exceptionReason,
                infoMessage = infoMessage,
                machException = out["crash_mach_exception"],
                signal = out["crash_signal"],
            )
        out[LEGACY_REASON] =
            KsCrashFields.legacyReason(
                out["crash_mach_exception"],
                out["crash_signal"],
                error?.obj("nsexception")?.prim("reason"),
                error?.prim("reason"),
            )

        crash?.arr("threads")?.let { threads ->
            out["crash_thread_count"] = threads.size.toString()
            val objs = threads.filterIsInstance<JsonObject>()
            val crashed = objs.firstOrNull { (it["crashed"] as? JsonPrimitive)?.booleanOrNull == true } ?: objs.firstOrNull()
            crashed?.prim("name")?.let { out["crash_thread_name"] = it }
            out.put("crash_thread_index", crashed, "index")
            crashed?.obj("backtrace")?.arr("contents")?.let { frames ->
                out["crash_stack_trace"] = formatStack(frames)
            }
            crashed?.obj("registers")?.let { out["crash_registers_json"] = it.toString() }
            out["crash_callstack_tree_json"] = threads.toString()
        }
        report.arr("binary_images")?.let { images ->
            out["crash_binary_images_json"] = images.toString()
            out["crash_binary_images_count"] = images.size.toString()
        }
        report.obj("user")?.let { out["crash_user_info_json"] = it.toString() }

        return out.ifEmpty { null }
    }

    /**
     * One line per frame. KSCrash's second frame is the link register, which is a caller only when
     * the crash is in a function that called nothing yet. When the crash is at the instruction a
     * call returned to (a Swift trap, right after the call that printed its message) it is the
     * first frame's address again, and is left out; the frame-pointer walk after it finds the caller.
     */
    internal fun formatStack(frames: JsonArray): String {
        val objs = frames.filterIsInstance<JsonObject>()
        fun addr(frame: JsonObject) = (frame["instruction_addr"] as? JsonPrimitive)?.longOrNull ?: 0L
        val shown = if (objs.size > 1 && addr(objs[0]) != 0L && addr(objs[0]) == addr(objs[1])) objs.filterIndexed { i, _ -> i != 1 } else objs
        return shown.joinToString("\n") { frame ->
            val symbol = frame.prim("symbol_name") ?: "??"
            val addr = addr(frame)
            val obj = frame.prim("object_name") ?: "??"
            val symAddr = (frame["symbol_addr"] as? JsonPrimitive)?.longOrNull ?: 0L
            val delta = if (addr >= symAddr) addr - symAddr else 0L
            "$obj 0x${addr.toString(16)} $symbol + $delta"
        }
    }
}
