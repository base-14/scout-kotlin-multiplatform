package io.base14.scout.ios

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals

class CrashStackTest {
    private fun frames(json: String) = Json.parseToJsonElement(json) as JsonArray

    private val assertionFailure =
        """{"symbol_name": "${'$'}ss17_assertionFailure", "symbol_addr": 6835847760, "instruction_addr": 6835847916, "object_name": "libswiftCore.dylib"}"""
    private val caller =
        """{"symbol_name": "${'$'}s10MovieSwift19scoutTestFatalCrashyyF", "symbol_addr": 4303265136, "instruction_addr": 4303265264, "object_name": "MovieSwift"}"""

    @Test
    fun aLinkRegisterThatIsThePcIsNotASecondFrame() {
        // A Swift fatalError, as KSCrash recorded it: the trap is the instruction its last call
        // returned to, so pc and lr are one address.
        val stack = IosCrashReporter.formatStack(frames("[$assertionFailure, $assertionFailure, $caller]"))
        assertEquals(
            listOf(
                "libswiftCore.dylib 0x19772c2ec \$ss17_assertionFailure + 156",
                "MovieSwift 0x1007e9df0 \$s10MovieSwift19scoutTestFatalCrashyyF + 128",
            ),
            stack.lines(),
        )
    }

    @Test
    fun aLinkRegisterThatIsACallerStays() {
        assertEquals(2, IosCrashReporter.formatStack(frames("[$assertionFailure, $caller]")).lines().size)
    }

    @Test
    fun onlyTheLinkRegisterFrameIsLeftOut() {
        // Repeated frames deeper down are recursion, and stay.
        val stack = IosCrashReporter.formatStack(frames("[$caller, $assertionFailure, $assertionFailure]"))
        assertEquals(3, stack.lines().size)
    }
}
