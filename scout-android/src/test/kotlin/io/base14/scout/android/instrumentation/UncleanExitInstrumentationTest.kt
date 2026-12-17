package io.base14.scout.android.instrumentation

import android.app.ApplicationExitInfo
import io.base14.scout.android.instrumentation.UncleanExitInstrumentation.ExitRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UncleanExitInstrumentationTest {
    private fun record(
        pid: Int,
        reason: Int,
        status: Int = 0,
        process: String = "com.example",
        timestamp: Long = 2_000,
    ) = ExitRecord(pid, process, reason, status, timestamp)

    @Test
    fun deathsNoHandlerCatchesAreUncleanExits() {
        assertTrue(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertTrue(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, 0))
        assertTrue(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_SIGNALED, 9))
        assertTrue(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_UNKNOWN, 0))
        assertTrue(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_EXIT_SELF, 1))
    }

    @Test
    fun userActionsUpdatesAndReportedCrashesAreNot() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
        )) {
            assertFalse(UncleanExitInstrumentation.isUncleanExit(reason, 0), "reason $reason")
        }
        assertFalse(UncleanExitInstrumentation.isUncleanExit(ApplicationExitInfo.REASON_EXIT_SELF, 0), "exit(0) is on purpose")
    }

    @Test
    fun onlyTheMarkersOwnProcessRecordDecides() {
        val records =
            listOf(
                record(5151, ApplicationExitInfo.REASON_USER_REQUESTED),
                record(4242, ApplicationExitInfo.REASON_LOW_MEMORY),
                record(4242, ApplicationExitInfo.REASON_CRASH, process = "com.example:service"),
            )
        assertEquals("low_memory", UncleanExitInstrumentation.osReasonFor(records, 4242, "com.example", since = 1_000))
        assertNull(
            UncleanExitInstrumentation.osReasonFor(listOf(record(4242, ApplicationExitInfo.REASON_USER_REQUESTED)), 4242, "com.example", since = 1_000),
            "swiped away",
        )
    }

    @Test
    fun aRecordFromBeforeTheMarkerIsAnEarlierProcessWithTheSamePid() {
        val old = record(4242, ApplicationExitInfo.REASON_LOW_MEMORY, timestamp = 500)
        assertNull(UncleanExitInstrumentation.osReasonFor(listOf(old), 4242, "com.example", since = 1_000))
    }

    @Test
    fun noRecordOfTheDeadProcessIsNoUncleanExit() {
        // A reboot or power loss: the dead process left no exit record.
        assertNull(UncleanExitInstrumentation.osReasonFor(listOf(record(5151, ApplicationExitInfo.REASON_LOW_MEMORY)), 4242, "com.example", since = 1_000))
        assertNull(UncleanExitInstrumentation.osReasonFor(emptyList(), 4242, "com.example", since = 1_000))
    }
}
