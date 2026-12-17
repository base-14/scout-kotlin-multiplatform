package io.base14.scout.ios

import io.base14.scout.core.MetricKitCrashes
import io.base14.scout.core.platform.isoUtc
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.Foundation.NSData
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUnitDuration
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.MetricKit.MXCrashDiagnostic
import platform.MetricKit.MXDiagnosticPayload
import platform.MetricKit.MXHangDiagnostic
import platform.MetricKit.MXMetricManager
import platform.MetricKit.MXMetricManagerSubscriberProtocol
import platform.darwin.NSObject

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal object IosMetricKitSubscriber {
    private var subscriber: Subscriber? = null

    fun start() {
        if (subscriber != null) return
        if (!isIos14OrLater()) return
        val s = Subscriber()
        subscriber = s
        MXMetricManager.sharedManager.addSubscriber(s)
    }

    private fun isIos14OrLater(): Boolean =
        NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion >= 14 }

    private class Subscriber : NSObject(), MXMetricManagerSubscriberProtocol {
        override fun didReceiveMetricPayloads(payloads: List<*>) {}

        override fun didReceiveDiagnosticPayloads(payloads: List<*>) {
            // Diagnostics from a stretch spent disabled are never reported.
            val reported =
                payloads.filterIsInstance<MXDiagnosticPayload>().filterNot {
                    ScoutEngine.occurredWhileDisabled((it.timeStampBegin.timeIntervalSince1970 * 1000).toLong())
                }
            val crashes =
                reported.flatMap { payload ->
                    payload.crashDiagnostics.orEmpty().filterIsInstance<MXCrashDiagnostic>().map { it to payload }
                }
            // Reports with a known signal claim their in-process copy first, so one without a
            // signal can't take the crash a same-signal report would have matched.
            val (withSignal, withoutSignal) = crashes.partition { (crash, _) -> crash.signal != null }
            (withSignal + withoutSignal).forEach { (crash, payload) -> reportCrash(crash, payload) }
            for (payload in reported) {
                payload.hangDiagnostics?.forEach { h ->
                    (h as? MXHangDiagnostic)?.let { reportHang(it, payload) }
                }
            }
        }

        private fun reportCrash(
            crash: MXCrashDiagnostic,
            payload: MXDiagnosticPayload,
        ) {
            val signal = crash.signal?.intValue
            val exceptionType = crash.exceptionType?.intValue
            val termination = crash.terminationReason
            val buildVersion = crash.metaData.applicationBuildVersion
            val begin = (payload.timeStampBegin.timeIntervalSince1970 * 1000).toLong()
            val end = (payload.timeStampEnd.timeIntervalSince1970 * 1000).toLong()
            // KSCrash already reported this crash at the launch after it; a watchdog or other
            // external kill is never caught in-process, so it is never a copy.
            if (ScoutEngine.absorbMetricKitCopy(begin, end, buildVersion, signal, termination)) return
            val reason = MetricKitCrashes.reason(termination, exceptionType, signal)
            // As earlier releases named it, so existing grouping and filters keep working.
            val attrs = mutableMapOf("crash.type" to "metrickit_crash")
            attrs["crash.reason"] = reason
            attrs["error.message"] = reason
            // MetricKit only says which payload window the crash fell in; its start is the closest time.
            attrs["crash.timestamp"] = isoUtc(begin)
            attrs["crash.timestamp_source"] = "metric_kit_payload_begin"
            attrs["crash.diagnostic_payload_time_begin"] = isoUtc(begin)
            attrs["crash.diagnostic_payload_time_end"] = isoUtc(end)
            signal?.let {
                attrs["crash.signal_number"] = it.toString()
                MetricKitCrashes.signalName(it)?.let { name -> attrs["crash.signal"] = name }
            }
            exceptionType?.let {
                attrs["crash.exception_type"] = it.toString()
                // The key earlier releases sent the exception type under.
                attrs["crash.mach_exception_code"] = it.toString()
                MetricKitCrashes.exceptionName(it)?.let { name -> attrs["crash.mach_exception"] = name }
            }
            crash.exceptionCode?.let { attrs["crash.exception_code"] = it.stringValue }
            termination?.let { attrs["crash.termination_reason"] = it }
            if (MetricKitCrashes.terminatedExternally(signal, termination)) attrs["crash.terminated_externally"] = "true"
            attrs["crash.application_build_version"] = buildVersion
            attrs["crash.os_version"] = crash.metaData.osVersion
            attrs["crash.device_type"] = crash.metaData.deviceType
            dataToString(crash.callStackTree.JSONRepresentation())?.let {
                attrs["crash.callstack_tree_json"] = it
            }
            // Charged to the session running at the crash, not the later one that delivers it.
            ScoutEngine.reportNativeCrash(attrs, ScoutEngine.metricKitSessionAttrs(begin, end), begin * 1_000_000L)
        }

        private fun reportHang(
            hang: MXHangDiagnostic,
            payload: MXDiagnosticPayload,
        ) {
            val durationMs =
                (hang.hangDuration.measurementByConvertingToUnit(NSUnitDuration.seconds).doubleValue * 1000).toLong()
            val stack = dataToString(hang.callStackTree.JSONRepresentation()) ?: ""
            val begin = (payload.timeStampBegin.timeIntervalSince1970 * 1000).toLong()
            val end = (payload.timeStampEnd.timeIntervalSince1970 * 1000).toLong()
            ScoutEngine.reportMetricKitHang(durationMs, stack, begin, end)
        }

        private fun dataToString(data: NSData): String? =
            NSString.create(data, NSUTF8StringEncoding) as String?
    }
}
