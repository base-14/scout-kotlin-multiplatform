package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class NativeCrashHandlerTest {
    private val report = "signal 11 SIGSEGV code 1 fault_addr 0x0\n#00 pc 0x7f00001000\n"

    @Test
    fun aReportSentAgainKeepsItsId() {
        // The id is a UUID, the same on every launch that sends the report.
        val id = NativeCrashHandler.reportIdOf(1_766_380_000_123L, report)
        assertEquals(id, NativeCrashHandler.reportIdOf(1_766_380_000_123L, report))
        assertEquals(36, id.length)
    }

    @Test
    fun anotherCrashHasAnotherId() {
        assertNotEquals(
            NativeCrashHandler.reportIdOf(1_766_380_000_123L, report),
            NativeCrashHandler.reportIdOf(1_766_380_000_124L, report),
        )
        assertNotEquals(
            NativeCrashHandler.reportIdOf(1_766_380_000_123L, report),
            NativeCrashHandler.reportIdOf(1_766_380_000_123L, report.replace("0x0", "0x8")),
        )
    }
}
