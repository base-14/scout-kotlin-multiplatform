package io.base14.scout.core

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ReportIdsTest {
    @Test
    fun theSameReportHasTheSameId() {
        assertEquals(ReportIds.of("anr", "install-1", "4410", "1766380000123"), ReportIds.of("anr", "install-1", "4410", "1766380000123"))
    }

    @Test
    fun anotherReportHasAnotherId() {
        val id = ReportIds.of("anr", "install-1", "4410", "1766380000123")
        assertNotEquals(id, ReportIds.of("anr", "install-1", "4410", "1766380000124"))
        assertNotEquals(id, ReportIds.of("anr", "install-2", "4410", "1766380000123"))
        // The parts are kept apart: "44" + "10" is not "4" + "410".
        assertNotEquals(ReportIds.of("44", "10"), ReportIds.of("4", "410"))
    }

    @Test
    fun itIsAVersion8Uuid() {
        val uuid = UUID.fromString(ReportIds.of("exit", "x", "1", "2"))
        assertEquals(8, uuid.version())
        assertEquals(2, uuid.variant())
    }
}
