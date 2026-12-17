package io.base14.scout.ios

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Fields of a KSCrash report that need more than copying a value across. */
internal object KsCrashFields {
    /**
     * Images whose crash info message says why the process stopped. Swift's runtime writes the
     * `fatalError`, force-unwrap and bounds-check text there; the others write theirs when they
     * abort. Other images can carry unrelated text (dyld's launch configuration, for one).
     */
    private val MESSAGE_IMAGES =
        listOf(
            "libswiftCore.dylib",
            "libdispatch.dylib",
            "libsystem_c.dylib",
            "libsystem_malloc.dylib",
            "libobjc.A.dylib",
        )

    /** Longest message used as the crash reason; the full text stays in `crash.info_message`. */
    const val MAX_REASON_LENGTH = 512

    /**
     * The crash info message of the first image in [MESSAGE_IMAGES] that has one, such as
     * `MyApp/HomeView.swift:20: Fatal error: Index out of range`.
     */
    fun crashInfoMessage(images: JsonArray?): String? {
        val withMessage =
            images.orEmpty().filterIsInstance<JsonObject>().mapNotNull { image ->
                val text = (image["crash_info_message"] as? JsonPrimitive)?.content?.trim()
                val name = (image["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                if (text.isNullOrEmpty()) null else name.substringAfterLast('/') to text
            }
        for (wanted in MESSAGE_IMAGES) {
            withMessage.firstOrNull { it.first == wanted }?.let { return it.second }
        }
        return null
    }

    /**
     * What the crash list groups and titles a KSCrash report by. An uncaught NSException or C++
     * exception: its name and reason (KSCrash writes the reason at `error.reason`; its Mach
     * section says EXC_CRASH for every one of them). A Swift trap reaches KSCrash as a bare
     * EXC_BREAKPOINT / SIGTRAP, so the runtime's message ("File.swift:20: Fatal error: ...")
     * says what happened. Otherwise the Mach exception or signal.
     */
    fun reason(
        exceptionName: String?,
        exceptionReason: String?,
        infoMessage: String?,
        machException: String?,
        signal: String?,
    ): String {
        val reason =
            when {
                exceptionReason != null && exceptionName != null -> "$exceptionName: $exceptionReason"
                exceptionReason != null -> exceptionReason
                infoMessage != null -> infoMessage
                exceptionName != null -> exceptionName
                else -> machException ?: signal ?: "Unknown"
            }
        return reason.take(MAX_REASON_LENGTH)
    }

    /**
     * The name of a Mach exception code. KSCrash names every code as a `kern_return_t`, which
     * only holds for `EXC_BAD_ACCESS`; a Swift trap (`EXC_BREAKPOINT`, code 1) came out as
     * `KERN_INVALID_ADDRESS`. Null when the code has no name we know.
     */
    fun machCodeName(
        exceptionName: String?,
        code: String?,
        ksCrashName: String?,
        cpuArch: String?,
    ): String? {
        if (exceptionName == null || exceptionName == "EXC_BAD_ACCESS") return ksCrashName
        if (cpuArch?.startsWith("arm") != true) return null
        return when (exceptionName to code) {
            "EXC_BREAKPOINT" to "1" -> "EXC_ARM_BREAKPOINT"
            "EXC_BAD_INSTRUCTION" to "1" -> "EXC_ARM_UNDEFINED"
            else -> null
        }
    }
}
