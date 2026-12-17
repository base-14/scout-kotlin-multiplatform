package io.base14.scout.android.instrumentation

import android.app.Application
import io.base14.scout.android.internal.CurrentScreen
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.platform.epochMillis
import io.base14.scout.core.platform.isoUtc
import io.base14.scout.core.platform.randomUuidString
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.io.File

internal class NativeCrashHandler(private val app: Application, private val core: ScoutCore) {
    private val crashFile = File(app.cacheDir, "scout_native_crash")
    private val imagesFile = File(app.cacheDir, "scout_native_images")

    fun install() {
        if (!loaded) return
        // Set aside before nativeInstall rewrites the images file, so a drain this launch
        // defers (it starts disabled) still reads the images of the process that crashed. One
        // slot per crash, so a crash still waiting from a deferred launch isn't overwritten.
        if (crashFile.exists()) {
            val slot = crashFile.lastModified()
            runCatching { crashFile.renameTo(File(app.cacheDir, "$PENDING_CRASH$slot")) }
            if (imagesFile.exists()) runCatching { imagesFile.renameTo(File(app.cacheDir, "$PENDING_IMAGES$slot")) }
        }
        // Kept until an enabled point when this launch starts disabled.
        core.runWhenEnabled { drainPending() }
        runCatching { nativeInstall(crashFile.absolutePath, imagesFile.absolutePath) }.onSuccess { installed = true }
    }

    private fun drainPending() {
        val pending = app.cacheDir.listFiles { f -> f.name.startsWith(PENDING_CRASH) }.orEmpty()
        for (file in pending.sortedBy { it.name.removePrefix(PENDING_CRASH).toLongOrNull() ?: 0L }) {
            val slot = file.name.removePrefix(PENDING_CRASH)
            runCatching { drainPrevious(file, File(app.cacheDir, "$PENDING_IMAGES$slot")) }
        }
        // The report files are gone now; until the batch is exported the crash lives only in
        // memory, and a launch that dies within the export interval would lose it.
        if (pending.isNotEmpty()) core.forceFlush()
    }

    private fun drainPrevious(
        pendingCrashFile: File,
        pendingImagesFile: File,
    ) {
        val crashedAt = pendingCrashFile.lastModified()
        if (core.occurredWhileDisabled(crashedAt)) {
            // Written by a crash while RUM was disabled: never reported.
            runCatching { pendingCrashFile.delete() }
            runCatching { pendingImagesFile.delete() }
            return
        }
        val report = runCatching { pendingCrashFile.readText() }.getOrNull()
        val images = runCatching { if (pendingImagesFile.exists()) pendingImagesFile.readText() else null }.getOrNull()
        runCatching { pendingCrashFile.delete() }
        runCatching { pendingImagesFile.delete() }
        if (report.isNullOrBlank()) return

        val parsed = NativeCrashReport.parse(report)
        val signalName = parsed.signalName
        val signalCode = parsed.signalCode

        val attrs =
            mutableMapOf<String, Any>(
                ScoutAttributes.CRASH_TYPE to "native_signal",
                ScoutAttributes.CRASH_SIGNAL to signalName,
                ScoutAttributes.CRASH_SIGNAL_NUMBER to parsed.signalNumber,
                "crash.signal_code" to signalCode,
                "crash.fault_address" to parsed.faultAddress,
                ScoutAttributes.CRASH_STACK_TRACE to parsed.frames.joinToString("\n"),
                "crash.registers_json" to registersToJson(parsed.registers),
                // The report file is written by the signal handler, so its time is the crash's.
                ScoutAttributes.CRASH_TIMESTAMP to isoUtc(crashedAt.takeIf { it > 0 } ?: epochMillis()),
                ScoutAttributes.CRASH_LAST_SCREEN to (core.lastPersistedScreenName() ?: CurrentScreen.name ?: ""),
            )
        val codeName = io.base14.scout.android.internal.CrashContext.signalCodeName(signalName, signalCode)
        attrs["crash.signal_code_name"] = codeName
        // Groups crashes by signal and code in the crash list, instead of one "native_signal" row.
        if (signalName.isNotEmpty()) {
            attrs[ScoutAttributes.CRASH_REASON] = if (codeName.isNotEmpty()) "$signalName ($codeName)" else signalName
        }
        attrs["crash.report_id"] = randomUuidString()
        attrs["crash.report_type"] = "native_signal"
        attrs["crash.report_version"] = "1.0"
        if (parsed.threadCount > 0) attrs["crash.thread_count"] = parsed.threadCount
        parsed.threadName?.let { attrs[ScoutAttributes.CRASH_THREAD_NAME] = it }
        parsed.threadId?.let { attrs["crash.thread_id"] = it }
        if (parsed.threadId != null && parsed.processId != null) {
            attrs["crash.thread_is_main"] = parsed.threadId == parsed.processId
        }
        parsed.abortMessage?.let { attrs["crash.abort_message"] = it }
        if (parsed.handlerFramesSkipped > 0) attrs["crash.handler_frames_skipped"] = parsed.handlerFramesSkipped
        if (parsed.callerFromLinkRegister) attrs["crash.caller_from_lr"] = true
        parsed.memoryMap.takeIf { it.isNotEmpty() }?.let { attrs["crash.memory_map"] = it }
        attrs.putAll(io.base14.scout.android.internal.CrashContext.collect(app))
        core.breadcrumbs.previousSessionJson.takeIf { it.isNotBlank() && it != "[]" }
            ?.let { attrs[ScoutAttributes.BREADCRUMBS] = it }
        core.lastPersistedSessionAttrs()?.let { attrs.putAll(it) }
        images?.takeIf { it.isNotBlank() }?.let {
            attrs["crash.binary_images_json"] = imagesToJson(it)
            attrs["crash.binary_images_count"] = it.lineSequence().count { l -> l.isNotBlank() }
        }

        // The abort message names the failure ("Thread suspension timed out: ..."), where the
        // signal alone says only SIGABRT. The crash list still groups by crash.reason.
        val message = parsed.abortMessage?.let { "Native crash ($signalName): ${it.lineSequence().first().take(200)}" }
        core.emit(ScoutSpans.NATIVE_CRASH, attrs, errorMessage = message ?: "Native crash ($signalName)")
        @Suppress("DEPRECATION")
        core.nativeCrashesCapturedThisLaunch++
        // Exit info finds this death already reported, whether the OS recorded it as a native
        // crash or, as it can when the handler re-raises the signal, as a JVM crash.
        core.markCrashReported(crashedAt.takeIf { it > 0 } ?: epochMillis())
    }

    private fun registersToJson(regs: Map<String, String>): String {
        val sb = StringBuilder("{")
        regs.entries.forEachIndexed { i, (k, v) ->
            if (i > 0) sb.append(",")
            sb.append("\"").append(k).append("\":\"").append(v).append("\"")
        }
        return sb.append("}").toString()
    }

    private fun imagesToJson(images: String): String {
        val sb = StringBuilder("[")
        var first = true
        for (line in images.lineSequence()) {
            val parts = line.trim().split(" ")
            if (parts.size < 2) continue
            if (!first) sb.append(",")
            first = false
            sb.append("{\"name\":\"").append(parts[0])
                .append("\",\"load_address\":\"").append(parts[1]).append("\"")
            if (parts.size >= 3 && parts[2].isNotEmpty()) {
                sb.append(",\"uuid\":\"").append(parts[2]).append("\"")
            }
            sb.append("}")
        }
        return sb.append("]").toString()
    }

    private external fun nativeInstall(
        crashPath: String,
        imagesPath: String,
    )

    companion object {
        /**
         * True while the signal handler is writing a crash report (the main thread may be stopped
         * in it), for at most 10 s, in case a chained handler recovers and the process lives on.
         */
        fun handlingCrash(): Boolean = installed && runCatching { nativeIsHandling() }.getOrDefault(false)

        @Volatile private var installed = false

        @JvmStatic
        private external fun nativeIsHandling(): Boolean

        const val PENDING_CRASH = "scout_native_crash.pending."
        const val PENDING_IMAGES = "scout_native_images.pending."

        // Lazy, so the ANR watchdog's [handlingCrash] doesn't load the library when crash tracking is off.
        val loaded: Boolean by lazy {
            runCatching {
                System.loadLibrary("scout_crash")
                true
            }.getOrDefault(false)
        }
    }
}
