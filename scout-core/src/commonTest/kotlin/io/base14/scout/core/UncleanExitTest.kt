package io.base14.scout.core

import io.base14.scout.core.session.PersistedSession
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UncleanExitTest {
    private val session = PersistedSession("s1", 1_000, 9_000, true, "1970-01-01T00:00:01Z")
    private fun json(s: PersistedSession) = Json.encodeToString(PersistedSession.serializer(), s)
    private val root = """{"traceId":"t","spanId":"s","name":"screen_view","startNanos":1,"attrs":{"screen.name":"Checkout"}}"""
    private val facts = ProcessFacts(pid = 4242, processName = "app", bootMillis = 100_000, appBuild = "7", osBuild = "22A1")
    private fun marker(
        since: Long = 5_000,
        facts: ProcessFacts = this.facts,
    ) = UncleanExit.encodeMarker(ForegroundMarker.of(since, facts))

    @Test
    fun aMarkerStillSetNamesTheSessionAndProcessThatDied() {
        val exit = UncleanExit.from(marker(), json(session), root)!!
        assertEquals("s1", exit.sessionId)
        assertEquals("1970-01-01T00:00:01Z", exit.sessionStartIso)
        assertEquals(9_000, exit.lastActiveMillis)
        assertEquals(5_000, exit.foregroundSinceMillis)
        assertEquals("Checkout", exit.lastScreen)
        assertEquals(4242, exit.pid)
        assertTrue(exit.sampled)
    }

    @Test
    fun noMarkerOrNoLiveSessionIsNoUncleanExit() {
        assertNull(UncleanExit.from(null, json(session), root), "went to the background")
        assertNull(UncleanExit.from(marker(), null, root))
        assertNull(UncleanExit.from(marker(), json(session.copy(ended = true)), root), "RUM turned off")
        assertNull(UncleanExit.from("garbage", json(session), root))
    }

    @Test
    fun lastActiveIsNeverBeforeTheForegroundTransition() {
        assertEquals(20_000, UncleanExit.from(marker(since = 20_000), json(session), null)!!.lastActiveMillis)
    }

    @Test
    fun aRebootAnUpdateOrADebuggerExplainsTheDeath() {
        val exit = UncleanExit.from(marker(), json(session), null)!!
        assertFalse(exit.explainedBy(facts.copy(pid = 5151, bootMillis = 100_000 + 20_000)), "same boot (clock drift)")
        assertTrue(exit.explainedBy(facts.copy(bootMillis = 100_000 + 3_600_000)), "rebooted")
        assertTrue(exit.explainedBy(facts.copy(appBuild = "8")), "app updated")
        assertTrue(exit.explainedBy(facts.copy(osBuild = "22B5")), "OS updated")
        assertFalse(exit.explainedBy(ProcessFacts()), "unknown facts are never compared")
        val debugged = UncleanExit.from(marker(facts = facts.copy(debugged = true)), json(session), null)!!
        assertTrue(debugged.explainedBy(facts))
    }
}
