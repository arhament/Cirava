package com.cirava.app.domain.driving

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** The session state machine, the abandon policy at its exact boundary, grants, retention and invariants. */
class DrivingStateMachineTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val me = AccountId("acct_me")
    private val circle = CircleId("c1")

    private fun session(state: DrivingSessionState = DrivingSessionState.Active, endedAt: Instant? = null, startedAt: Instant = now) =
        DrivingSession(DrivingSessionId("d1"), me, DrivingStartMode.UserStarted, startedAt, state, endedAt)

    @Test
    fun `the table - Active ends two ways and nothing leaves a terminal state`() {
        val expected = mapOf(
            DrivingSessionState.Active to setOf(DrivingSessionState.Completed, DrivingSessionState.Abandoned),
            DrivingSessionState.Completed to emptySet(),
            DrivingSessionState.Abandoned to emptySet()
        )
        DrivingSessionState.entries.forEach { from -> DrivingSessionState.entries.forEach { to ->
            assertEquals("$from -> $to", to in expected.getValue(from), DrivingSessionTransitions.canTransition(from, to))
        } }
        assertFalse(DrivingSessionTransitions.canTransition(DrivingSessionState.Completed, DrivingSessionState.Active))
        assertFalse(DrivingSessionTransitions.canTransition(DrivingSessionState.Abandoned, DrivingSessionState.Completed))
    }

    @Test
    fun `terminal fields follow the state, and a session cannot end before it started`() {
        assertThrows(IllegalArgumentException::class.java) { session(DrivingSessionState.Completed) }
        assertThrows(IllegalArgumentException::class.java) { session(DrivingSessionState.Active, endedAt = now) }
        assertThrows(IllegalArgumentException::class.java) { session(DrivingSessionState.Completed, endedAt = now.minusSeconds(1)) }
        assertThrows(IllegalArgumentException::class.java) { EvidenceSummary(sampleCount = 1, usableSampleCount = 2) }
        assertThrows(IllegalArgumentException::class.java) { InteractionSummary(appOpened = -1) }
        assertThrows(IllegalArgumentException::class.java) { DrivingSessionId(" ") }
    }

    @Test
    fun `elapsed time freezes at the end and never goes negative`() {
        val s = session()
        assertEquals(Duration.ofMinutes(10), s.elapsedAt(now.plusSeconds(600)))
        assertEquals(Duration.ZERO, s.elapsedAt(now.minusSeconds(5)))
        val ended = s.copy(state = DrivingSessionState.Completed, endedAt = now.plusSeconds(120))
        assertEquals(Duration.ofSeconds(120), ended.elapsedAt(now.plusSeconds(9000)))
    }

    @Test
    fun `abandonment is exactly idleAfter past the last observation - start, evidence or interaction`() {
        val policy = DrivingAbandonPolicy(Duration.ofHours(2))
        val s = session()
        assertFalse(policy.isAbandoned(s, now.plus(Duration.ofHours(2)).minusMillis(1)))
        assertTrue(policy.isAbandoned(s, now.plus(Duration.ofHours(2))))
        // Evidence twenty minutes in pushes the deadline out by twenty minutes.
        val seen = s.copy(evidence = EvidenceSummary(sampleCount = 1, lastEvidenceAt = now.plusSeconds(1200)))
        assertFalse(policy.isAbandoned(seen, now.plus(Duration.ofHours(2))))
        assertTrue(policy.isAbandoned(seen, now.plus(Duration.ofHours(2)).plusSeconds(1200)))
        // So does an interaction.
        val touched = s.copy(interactions = InteractionSummary(screenOn = 1, lastInteractionAt = now.plusSeconds(3000)))
        assertEquals(now.plusSeconds(3000), touched.lastObservedAt)
        assertFalse(policy.isAbandoned(touched, now.plus(Duration.ofHours(2)).plusSeconds(2999)))
        // Ended sessions are never abandoned.
        assertFalse(policy.isAbandoned(s.copy(state = DrivingSessionState.Completed, endedAt = now), now.plus(Duration.ofDays(9))))
    }

    @Test
    fun `a grant expires by the clock, is revoked only with a time, and cannot expire before it was made`() {
        val g = DrivingShareGrant(DrivingGrantId("g"), me, circle, now, expiresAt = now.plusSeconds(3600))
        assertEquals(DrivingGrantState.Granted, DrivingGrantPolicy.evaluate(g, now.plusSeconds(3599)))
        assertEquals(DrivingGrantState.Expired, DrivingGrantPolicy.evaluate(g, now.plusSeconds(3600)))
        assertTrue(DrivingGrantPolicy.isEffective(g.copy(expiresAt = null), now.plus(Duration.ofDays(400))))
        val revoked = g.copy(state = DrivingGrantState.Revoked, revokedAt = now.plusSeconds(10))
        assertEquals(DrivingGrantState.Revoked, DrivingGrantPolicy.evaluate(revoked, now))
        assertThrows(IllegalArgumentException::class.java) { g.copy(state = DrivingGrantState.Revoked) }
        assertThrows(IllegalArgumentException::class.java) { g.copy(expiresAt = now) }
    }

    @Test
    fun `retention keeps the active session and a week of ended ones, newest first, capped`() {
        val policy = DrivingRetentionPolicy(Duration.ofDays(7), maxSessions = 3)
        val active = session()
        val old = session(DrivingSessionState.Completed, endedAt = now.minus(Duration.ofDays(8)), startedAt = now.minus(Duration.ofDays(8)).minusSeconds(60)).copy(id = DrivingSessionId("old"))
        val recent = (1..4).map { i ->
            session(DrivingSessionState.Completed, endedAt = now.minusSeconds(i * 100L), startedAt = now.minusSeconds(i * 100L + 60)).copy(id = DrivingSessionId("r$i"))
        }
        val kept = policy.apply(listOf(old, active) + recent, now)
        assertEquals(listOf("d1", "r1", "r2"), kept.map { it.id.value })
    }
}
