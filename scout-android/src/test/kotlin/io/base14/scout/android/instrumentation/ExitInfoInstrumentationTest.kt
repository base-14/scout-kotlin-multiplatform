package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals

class ExitInfoInstrumentationTest {
    @Test
    fun recordsAreReadUpToTheOldestOneStillWaitingForItsExport() {
        // Records at 200, 300 and 400 since the last launch (which read up to 100); 300 was sent.
        assertEquals(299, ExitInfoInstrumentation.readUpTo(last = 100, newest = 400, oldestSent = 300))
    }

    @Test
    fun withNothingSentEveryRecordIsRead() {
        assertEquals(400, ExitInfoInstrumentation.readUpTo(last = 100, newest = 400, oldestSent = null))
        assertEquals(100, ExitInfoInstrumentation.readUpTo(last = 100, newest = 100, oldestSent = null))
    }

    @Test
    fun neverBackPastTheLastRead() {
        assertEquals(100, ExitInfoInstrumentation.readUpTo(last = 100, newest = 400, oldestSent = 50))
    }

    @Test
    fun deliveredMarksAreKeptOnlyForRecordsStillToRead() {
        val delivered = setOf("250:11", "300:12", "450:13")
        assertEquals(setOf("300:12", "450:13"), ExitInfoInstrumentation.stillUnread(delivered, readUpTo = 299))
        assertEquals(emptySet(), ExitInfoInstrumentation.stillUnread(delivered, readUpTo = 450))
    }
}
