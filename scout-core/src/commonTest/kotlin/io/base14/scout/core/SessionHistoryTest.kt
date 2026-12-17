package io.base14.scout.core

import io.base14.scout.core.platform.InMemoryKeyValueStore
import io.base14.scout.core.session.SessionManager
import io.base14.scout.core.session.SessionRecord
import io.base14.scout.core.session.sessionAt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionHistoryTest {
    private val min = 60_000L
    private val idle = 30 * min
    private val t0 = 1_800_000_000_000L

    private fun config() = ScoutConfig(serviceName = "svc", endpoint = "http://localhost:4318", sessionSampleRate = 100.0)

    @Test
    fun theSessionRunningAtATimeIsTheLatestStartedThatHadNotGoneIdle() {
        val history = listOf(SessionRecord("a", 0, 50 * min), SessionRecord("b", 60 * min, 90 * min))
        assertEquals("a", sessionAt(history, 59 * min, idle)?.id)
        assertEquals("b", sessionAt(history, 61 * min, idle)?.id)
        assertNull(sessionAt(history, 90 * min + idle + 1, idle), "idle past the timeout")
    }

    @Test
    fun aTimeRoundedDownToTheMinuteFindsTheSessionStartedJustAfter() {
        assertEquals("a", sessionAt(listOf(SessionRecord("a", 30_000, 5 * min)), 0, idle, roundedToMinute = true)?.id)
        assertNull(sessionAt(listOf(SessionRecord("a", 61_000, 5 * min)), 0, idle, roundedToMinute = true))
        assertNull(sessionAt(listOf(SessionRecord("a", 30_000, 5 * min)), 0, idle), "an exact time is never rounded")
    }

    @Test
    fun sessionsAreRecordedAcrossLaunchesAndForgottenWhenRumIsTurnedOff() {
        var now = t0
        val store = InMemoryKeyValueStore()
        val first = SessionManager(config(), store, { now })
        val firstId = first.sessionId()
        now += 5 * min
        first.touch()
        now += 3 * 60 * min
        // A later launch, past the idle timeout: a new session, the old one still in the history.
        val second = SessionManager(config(), store, { now })
        assertEquals(firstId, second.sessionAt(t0 + 4 * min)?.id)
        assertEquals(second.sessionId(), second.sessionAt(now)?.id)
        second.disable()
        assertNull(SessionManager(config(), store, { now }).sessionAt(t0 + 4 * min))
    }
}
