package io.base14.scout.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetricKitCrashesTest {
    @Test
    fun watchdogKillsAreNamedByCause() {
        assertEquals(
            "Watchdog: scene-create timeout",
            MetricKitCrashes.reason(
                "<RBSTerminateContext| domain:10 code:0x8BADF00D explanation:scene-create watchdog transgression: " +
                    "application<com.example.app>:412 exhausted real (wall clock) time allowance of 19.97 seconds",
                10,
                9,
            ),
        )
        assertEquals("Watchdog termination", MetricKitCrashes.reason("Namespace FRONTBOARD, Code 0x8badf00d", null, 9))
    }

    @Test
    fun otherTerminationsDropPerReportIds() {
        val a = MetricKitCrashes.reason("Namespace JETSAM, Code 0x1234 application<com.example.app>:412 used 512.4 MB", null, 9)
        val b = MetricKitCrashes.reason("Namespace JETSAM, Code 0x1234 application<com.example.app>:977 used 498.1 MB", null, 9)
        assertEquals(a, b)
        assertEquals("Namespace JETSAM, Code 0x1234 app used N MB", a)
    }

    @Test
    fun withoutTerminationTheExceptionAndSignalNameIt() {
        assertEquals("EXC_BAD_ACCESS (SIGSEGV)", MetricKitCrashes.reason(null, 1, 11))
        assertEquals("EXC_CRASH (SIGABRT)", MetricKitCrashes.reason("", 10, 6))
        assertEquals("SIGTRAP", MetricKitCrashes.reason(null, null, 5))
        assertEquals("MetricKit crash", MetricKitCrashes.reason(null, null, null))
    }

    @Test
    fun externalTerminations() {
        assertTrue(MetricKitCrashes.terminatedExternally(9, null))
        assertTrue(MetricKitCrashes.terminatedExternally(null, "Code 0xdead10cc"))
        assertFalse(MetricKitCrashes.terminatedExternally(11, null))
    }

    @Test
    fun sameSignalIsPreferredOverUnknownSignal() {
        val recent =
            mutableListOf(
                MetricKitCrashes.InProcessCrash(epochMillis = 1_000_000, version = "1", signal = null),
                MetricKitCrashes.InProcessCrash(epochMillis = 1_000_100, version = "1", signal = 6),
            )
        assertTrue(MetricKitCrashes.absorbDuplicate(recent, 999_000, 1_001_000, "1", 6, null))
        assertEquals(listOf(MetricKitCrashes.InProcessCrash(epochMillis = 1_000_000, version = "1", signal = null)), recent)
    }

    @Test
    fun crashOutsideThePayloadWindowIsNotACopy() {
        val recent = mutableListOf(MetricKitCrashes.InProcessCrash(epochMillis = 10_000_000, version = "1", signal = 11))
        assertFalse(MetricKitCrashes.absorbDuplicate(recent, 0, 1_000_000, "1", 11, null))
        assertEquals(1, recent.size)
    }

    @Test
    fun storedListKeepsOneWeekAndRoundTrips() {
        val now = 30L * 24 * 60 * 60 * 1000
        val old = MetricKitCrashes.InProcessCrash(epochMillis = now - 8L * 24 * 60 * 60 * 1000, version = "1", signal = 11)
        val fresh = MetricKitCrashes.InProcessCrash(epochMillis = now - 1_000, version = null, signal = null)
        val decoded = MetricKitCrashes.decode(MetricKitCrashes.encode(listOf(old, fresh), now))
        assertEquals(listOf(fresh), decoded)
        assertTrue(MetricKitCrashes.decode("not json").isEmpty())
    }
}
