package io.base14.scout.ios

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KsCrashFieldsTest {
    private fun images(json: String) = Json.parseToJsonElement(json) as JsonArray

    private fun report(error: String, images: String = "[]", arch: String = "arm64e"): JsonObject =
        Json.parseToJsonElement(
            """
            {"report": {"timestamp": "2026-12-16T14:47:13.277400Z", "id": "R1"},
             "system": {"cpu_arch": "$arch", "CFBundleVersion": "1400"},
             "crash": {"error": $error, "threads": []},
             "binary_images": $images}
            """,
        ).jsonObject

    private val swiftTrap =
        """
        {"type": "mach", "address": 6835847916,
         "mach": {"exception_name": "EXC_BREAKPOINT", "code": 1, "code_name": "KERN_INVALID_ADDRESS", "subcode": 0},
         "signal": {"name": "SIGTRAP", "signal": 5, "code": 0}}
        """

    private val swiftImages =
        """
        [{"name": "/usr/lib/dyld", "crash_info_message": "dyld4 config: DYLD_ROOT_PATH=/x"},
         {"name": "/App.app/App"},
         {"name": "/usr/lib/swift/libswiftCore.dylib",
          "crash_info_message": "App/HomeView.swift:20: Fatal error: Index out of range\n"}]
        """

    @Test
    fun swiftMessageComesFromTheSwiftRuntimeImage() {
        assertEquals("App/HomeView.swift:20: Fatal error: Index out of range", KsCrashFields.crashInfoMessage(images(swiftImages)))
    }

    @Test
    fun messagesOfOtherImagesAreIgnored() {
        assertNull(KsCrashFields.crashInfoMessage(images("""[{"name": "/usr/lib/dyld", "crash_info_message": "dyld4 config"}]""")))
        assertNull(KsCrashFields.crashInfoMessage(images("""[{"name": "/x/libswiftCore.dylib", "crash_info_message": "  \n"}]""")))
        assertNull(KsCrashFields.crashInfoMessage(null))
    }

    @Test
    fun swiftTrapIsGroupedAndTitledByItsMessage() {
        val parsed = IosCrashReporter.parseReport(report(swiftTrap, swiftImages))!!
        assertEquals("App/HomeView.swift:20: Fatal error: Index out of range", parsed["crash_reason"])
        assertEquals("App/HomeView.swift:20: Fatal error: Index out of range", parsed["crash_info_message"])
        // The Mach and signal names stay where filters read them.
        assertEquals("EXC_BREAKPOINT", parsed["crash_mach_exception"])
        assertEquals("SIGTRAP", parsed["crash_signal"])
        assertEquals("EXC_ARM_BREAKPOINT", parsed["crash_mach_code_name"])
    }

    @Test
    fun longMessageIsCutForTheReasonOnly() {
        val long = "x".repeat(2000)
        val parsed =
            IosCrashReporter.parseReport(
                report(swiftTrap, """[{"name": "/x/libswiftCore.dylib", "crash_info_message": "$long"}]"""),
            )!!
        assertEquals(KsCrashFields.MAX_REASON_LENGTH, parsed["crash_reason"]!!.length)
        assertEquals(long, parsed["crash_info_message"])
    }

    @Test
    fun crashWithoutMessageKeepsTheExceptionName() {
        val parsed = IosCrashReporter.parseReport(report(swiftTrap))!!
        assertEquals("EXC_BREAKPOINT", parsed["crash_reason"])
        assertNull(parsed["crash_info_message"])
    }

    @Test
    fun badAccessKeepsTheKernelCodeName() {
        val error =
            """
            {"type": "mach", "mach": {"exception_name": "EXC_BAD_ACCESS", "code": 1, "code_name": "KERN_INVALID_ADDRESS"},
             "signal": {"name": "SIGSEGV", "signal": 11}}
            """
        val parsed = IosCrashReporter.parseReport(report(error))!!
        assertEquals("KERN_INVALID_ADDRESS", parsed["crash_mach_code_name"])
        assertEquals("EXC_BAD_ACCESS", parsed["crash_reason"])
    }

    @Test
    fun nsExceptionIsTitledByItsNameAndReason() {
        // As KSCrash 2 writes an uncaught NSException: EXC_CRASH / SIGABRT, the reason at error.reason.
        val error =
            """
            {"mach": {"exception": 10, "exception_name": "EXC_CRASH", "code": 0, "subcode": 0},
             "signal": {"signal": 6, "name": "SIGABRT", "code": 0},
             "address": 0, "reason": "scout-test: uncaught NSException", "type": "nsexception",
             "nsexception": {"name": "NSInvalidArgumentException", "userInfo": null}}
            """
        val parsed = IosCrashReporter.parseReport(report(error))!!
        assertEquals("NSInvalidArgumentException: scout-test: uncaught NSException", parsed["crash_reason"])
        assertEquals("NSInvalidArgumentException", parsed["crash_nsexception_name"])
        assertEquals("EXC_CRASH", parsed["crash_mach_exception"])
        assertNull(parsed["crash_mach_code_name"])
    }

    @Test
    fun cppExceptionIsTitledByItsTypeAndMessage() {
        val error =
            """
            {"mach": {"exception_name": "EXC_CRASH"}, "signal": {"name": "SIGABRT", "signal": 6},
             "reason": "vector::_M_range_check", "type": "cpp_exception",
             "cpp_exception": {"name": "std::out_of_range"}}
            """
        assertEquals("std::out_of_range: vector::_M_range_check", IosCrashReporter.parseReport(report(error))!!["crash_reason"])
    }

    @Test
    fun reasonFallsBackInOrder() {
        assertEquals("Boom", KsCrashFields.reason(null, "Boom", "msg", "EXC_CRASH", "SIGABRT"))
        assertEquals("msg", KsCrashFields.reason(null, null, "msg", "EXC_BREAKPOINT", "SIGTRAP"))
        assertEquals("NSGenericException", KsCrashFields.reason("NSGenericException", null, null, "EXC_CRASH", "SIGABRT"))
        assertEquals("SIGSEGV", KsCrashFields.reason(null, null, null, null, "SIGSEGV"))
        assertEquals("Unknown", KsCrashFields.reason(null, null, null, null, null))
    }

    @Test
    fun machCodeNames() {
        assertEquals("KERN_PROTECTION_FAILURE", KsCrashFields.machCodeName("EXC_BAD_ACCESS", "2", "KERN_PROTECTION_FAILURE", "arm64"))
        assertEquals("EXC_ARM_BREAKPOINT", KsCrashFields.machCodeName("EXC_BREAKPOINT", "1", "KERN_INVALID_ADDRESS", "arm64e"))
        assertEquals("EXC_ARM_UNDEFINED", KsCrashFields.machCodeName("EXC_BAD_INSTRUCTION", "1", "KERN_INVALID_ADDRESS", "arm64"))
        // Codes we can't name are left out rather than named as kernel return codes.
        assertNull(KsCrashFields.machCodeName("EXC_CRASH", "0", "KERN_SUCCESS", "arm64"))
        assertNull(KsCrashFields.machCodeName("EXC_BREAKPOINT", "1", "KERN_INVALID_ADDRESS", "x86_64"))
    }
}
