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
            "libswift_Concurrency.dylib",
            "libdispatch.dylib",
            "libsystem_c.dylib",
            "libsystem_malloc.dylib",
            "libobjc.A.dylib",
        )

    /**
     * Longest crash reason; the full text stays in `crash.info_message` / `crash.exception_reason`.
     */
    const val MAX_REASON_LENGTH = 512

    private val HEX = Regex("0x[0-9a-fA-F]{4,}")
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val NUMBER = Regex("\\b\\d+\\b")

    /** `File.swift:20: ` at the start of a Swift runtime message. */
    private val SWIFT_LOCATION = Regex("^([^\\n]*?\\.swift:\\d+: )")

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
     * What the crash list groups and titles a KSCrash report by (`crash.reason`, and
     * `error.message` on `native_crash`), the same for every occurrence of one crash:
     * - an uncaught NSException or C++ exception: `Name: reason`. KSCrash writes the reason at
     *   `error.reason`; its Mach section says EXC_CRASH for every one of them.
     * - a Swift trap, which reaches KSCrash as a bare EXC_BREAKPOINT / SIGTRAP: the runtime's
     *   message, `File.swift:20: Fatal error: ...`. The file and line stay: they are the call site.
     * - otherwise the Mach exception or signal, as before.
     * Pointers, UUIDs and other numbers in the text become `…` (see [normalise]); the raw text is
     * in `crash.exception_reason` / `crash.info_message`.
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
                exceptionReason != null && exceptionName != null -> "$exceptionName: ${normalise(exceptionReason)}"
                exceptionReason != null -> normalise(exceptionReason)
                infoMessage != null -> normaliseSwiftMessage(infoMessage)
                exceptionName != null -> exceptionName
                else -> machException ?: signal ?: "Unknown"
            }
        return reason.take(MAX_REASON_LENGTH)
    }

    /** The reason earlier releases sent, kept on the `app_crash` sibling. */
    fun legacyReason(
        machException: String?,
        signal: String?,
        nsExceptionReason: String?,
        errorReason: String?,
    ): String = machException ?: signal ?: nsExceptionReason ?: errorReason ?: "Unknown"

    /**
     * [text] with what differs between occurrences of one crash replaced by `…`: pointers and
     * other hex values of 4+ digits (`0x…`), UUIDs and standalone numbers (indexes, counts).
     */
    fun normalise(text: String): String =
        text
            .replace(UUID, "…")
            .replace(HEX, "0x…")
            .replace(NUMBER, "…")

    /** As [normalise], keeping the `File.swift:20: ` location at the start. */
    fun normaliseSwiftMessage(message: String): String {
        val location = SWIFT_LOCATION.find(message)?.value ?: ""
        return location + normalise(message.removePrefix(location))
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
