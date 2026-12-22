package io.base14.scout.android.instrumentation

import android.app.Application
import android.os.Build
import android.system.Os
import io.base14.scout.android.internal.CurrentScreen
import io.base14.scout.core.ScoutCore
import io.base14.scout.core.platform.epochMillis
import io.base14.scout.core.platform.isoUtc
import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.semantics.ScoutSpans
import java.io.File
import java.util.UUID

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
        // Counted for the one flush at the end of startup (see Scout.initialize). The report
        // files are deleted once their export succeeds (ScoutCore.replaySaved).
        replayedThisLaunch += pending.size
    }

    private fun drainPrevious(
        pendingCrashFile: File,
        pendingImagesFile: File,
    ) {
        val crashedAt = modifiedMillis(pendingCrashFile)
        if (core.occurredWhileDisabled(crashedAt)) {
            // Written by a crash while RUM was disabled: never reported.
            runCatching { pendingCrashFile.delete() }
            runCatching { pendingImagesFile.delete() }
            return
        }
        val report = runCatching { pendingCrashFile.readText() }.getOrNull()
        val images = runCatching { if (pendingImagesFile.exists()) pendingImagesFile.readText() else null }.getOrNull()
        if (report.isNullOrBlank()) {
            runCatching { pendingCrashFile.delete() }
            runCatching { pendingImagesFile.delete() }
            return
        }
        val reportId = reportIdOf(crashedAt, report)
        // What the process before this one left, as when the report was first sent.
        val context =
            core.replayContext(reportId) {
                buildMap {
                    put(ScoutAttributes.CRASH_LAST_SCREEN, core.lastPersistedScreenName() ?: CurrentScreen.name ?: "")
                    core.breadcrumbs.previousSessionJson.takeIf { it.isNotBlank() && it != "[]" }
                        ?.let { put(ScoutAttributes.BREADCRUMBS, it) }
                    core.lastPersistedSessionAttrs()?.forEach { (k, v) -> put(k, v.toString()) }
                }
            }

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
            )
        val codeName = io.base14.scout.android.internal.CrashContext.signalCodeName(signalName, signalCode)
        attrs["crash.signal_code_name"] = codeName
        // Groups crashes by signal and code in the crash list, instead of one "native_signal" row.
        if (signalName.isNotEmpty()) {
            attrs[ScoutAttributes.CRASH_REASON] = if (codeName.isNotEmpty()) "$signalName ($codeName)" else signalName
        }
        attrs["crash.report_id"] = reportId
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
        attrs.putAll(context)
        images?.takeIf { it.isNotBlank() }?.let {
            attrs["crash.binary_images_json"] = imagesToJson(it)
            attrs["crash.binary_images_count"] = it.lineSequence().count { l -> l.isNotBlank() }
        }

        // The abort message names the failure ("Thread suspension timed out: ..."), where the
        // signal alone says only SIGABRT. The crash list still groups by crash.reason. Addresses
        // and numbers are masked here, so one failure has one status message; the exact text is
        // in crash.abort_message.
        val message = parsed.abortMessage?.let { "Native crash ($signalName): ${statusText(it)}" }
        core.replaySaved(
            emit = { core.emit(ScoutSpans.NATIVE_CRASH, attrs, errorMessage = message ?: "Native crash ($signalName)") },
            delete = {
                runCatching { pendingCrashFile.delete() }
                runCatching { pendingImagesFile.delete() }
                core.forgetReplayContext(reportId)
            },
        )
        @Suppress("DEPRECATION")
        core.nativeCrashesCapturedThisLaunch++
        // Exit info finds this death already reported, whether the OS recorded it as a native
        // crash or, as it can when the handler re-raises the signal, as a JVM crash.
        core.markCrashReported(crashedAt.takeIf { it > 0 } ?: epochMillis())
    }

    /**
     * When the signal handler wrote [file], in milliseconds. File.lastModified has only whole
     * seconds on some Android versions (Android 10 among them); stat's st_mtim has the rest.
     */
    private fun modifiedMillis(file: File): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { Os.stat(file.path).st_mtim }.getOrNull()?.let { return it.tv_sec * 1_000L + it.tv_nsec / 1_000_000L }
        }
        return file.lastModified()
    }

    private fun statusText(abortMessage: String): String =
        abortMessage.lineSequence().first()
            .replace(HEX, "0x…")
            .replace(NUMBER, "…")
            .take(200)

    private fun registersToJson(regs: Map<String, String>): String {
        val sb = StringBuilder("{")
        regs.entries.forEachIndexed { i, (k, v) ->
            if (i > 0) sb.append(",")
            sb.append("\"").append(k).append("\":\"").append(v).append("\"")
        }
        return sb.append("}").toString()
    }

    private fun imagesToJson(images: String): String = NativeImages.toJson(images)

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

        private val HEX = Regex("0x[0-9a-fA-F]+")
        private val NUMBER = Regex("\\b\\d+\\b")

        /**
         * The report's crash.report_id, from the report itself: a launch that sends it again (the
         * one before died before the export was confirmed) sends it under the same id.
         */
        internal fun reportIdOf(
            crashedAt: Long,
            report: String,
        ): String = UUID.nameUUIDFromBytes("$crashedAt\n$report".toByteArray()).toString()

        /** NDK reports drained this launch, read once by startup's flush. */
        @Volatile var replayedThisLaunch = 0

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
