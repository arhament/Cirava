package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The two state machines and the invariants the records enforce on themselves. The
 * exhaustive transition tables are the contract (docs/adr/0019).
 */
class SafetyStateMachineTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val circle = CircleId("c1")

    private fun session(
        state: SafetySessionState = SafetySessionState.Active,
        endedAt: Instant? = null,
        missedObservedAt: Instant? = null,
        expectedUntil: Instant = now.plusSeconds(3600)
    ) = SafetySession(SafetySessionId("s1"), me, circle, SafetySessionKind.CheckIn, null, now, expectedUntil, state, endedAt, missedObservedAt)

    private fun alert(
        state: SafetyAlertState = SafetyAlertState.Open,
        acks: List<Acknowledgement> = emptyList(),
        resolvedAt: Instant? = null,
        resolution: SafetyAlertResolution? = null,
        deliveries: Map<AccountId, DeliveryStatus> = mapOf(sara to DeliveryStatus.AwaitingRemoteCapability)
    ) = SafetyAlert(SafetyAlertId("a1"), me, circle, SafetyAlertCause.HelpRequested, now, state, acks, resolvedAt, resolution, deliveries)

    // ---- session transitions ------------------------------------------------------------

    @Test
    fun `the session table - Active leaves three ways and nothing leaves a terminal state`() {
        val s = SafetySessionState.entries
        val expected = mapOf(
            SafetySessionState.Active to setOf(SafetySessionState.Completed, SafetySessionState.Cancelled, SafetySessionState.Missed),
            SafetySessionState.Completed to emptySet(),
            SafetySessionState.Cancelled to emptySet(),
            SafetySessionState.Missed to emptySet()
        )
        s.forEach { from -> s.forEach { to ->
            assertEquals("$from -> $to", to in expected.getValue(from), SafetySessionTransitions.canTransition(from, to))
        } }
        assertFalse(SafetySessionState.Active.isTerminal)
        assertTrue(listOf(SafetySessionState.Completed, SafetySessionState.Cancelled, SafetySessionState.Missed).all { it.isTerminal })
    }

    @Test
    fun `Completed to Active, Missed to Completed and Cancelled to anything are all refused`() {
        assertFalse(SafetySessionTransitions.canTransition(SafetySessionState.Completed, SafetySessionState.Active))
        assertFalse(SafetySessionTransitions.canTransition(SafetySessionState.Missed, SafetySessionState.Completed))
        assertFalse(SafetySessionTransitions.canTransition(SafetySessionState.Cancelled, SafetySessionState.Completed))
        assertFalse(SafetySessionTransitions.canTransition(SafetySessionState.Cancelled, SafetySessionState.Missed))
    }

    // ---- deadline policy ------------------------------------------------------------------

    @Test
    fun `the deadline is inclusive - one millisecond before is running, the instant itself is missed`() {
        val s = session(expectedUntil = now.plusSeconds(60))
        assertFalse(SafetySessionPolicy.isPastDeadline(s, now.plusSeconds(60).minusMillis(1)))
        assertEquals(SafetySessionState.Active, SafetySessionPolicy.evaluate(s, now.plusSeconds(60).minusMillis(1)))
        assertTrue(SafetySessionPolicy.isPastDeadline(s, now.plusSeconds(60)))
        assertEquals(SafetySessionState.Missed, SafetySessionPolicy.evaluate(s, now.plusSeconds(60)))
        assertEquals(SafetySessionState.Missed, SafetySessionPolicy.evaluate(s, now.plusSeconds(86400 * 3)))
    }

    @Test
    fun `a session that already ended is never re-evaluated as missed`() {
        val done = session(SafetySessionState.Completed, endedAt = now.plusSeconds(10), expectedUntil = now.plusSeconds(60))
        assertFalse(SafetySessionPolicy.isPastDeadline(done, now.plusSeconds(3600)))
        assertEquals(SafetySessionState.Completed, SafetySessionPolicy.evaluate(done, now.plusSeconds(3600)))
        val cancelled = session(SafetySessionState.Cancelled, endedAt = now.plusSeconds(10), expectedUntil = now.plusSeconds(60))
        assertEquals(SafetySessionState.Cancelled, SafetySessionPolicy.evaluate(cancelled, now.plusSeconds(3600)))
    }

    @Test
    fun `remaining time never goes negative`() {
        val s = session(expectedUntil = now.plusSeconds(90))
        assertEquals(Duration.ofSeconds(90), s.remainingAt(now))
        assertEquals(Duration.ZERO, s.remainingAt(now.plusSeconds(90)))
        assertEquals(Duration.ZERO, s.remainingAt(now.plusSeconds(9000)))
    }

    // ---- session invariants ---------------------------------------------------------------

    @Test
    fun `a session must end after it starts and its terminal fields must match its state`() {
        assertThrows(IllegalArgumentException::class.java) { session(expectedUntil = now) }
        assertThrows(IllegalArgumentException::class.java) { session(SafetySessionState.Completed) }
        assertThrows(IllegalArgumentException::class.java) { session(SafetySessionState.Active, endedAt = now) }
        assertThrows(IllegalArgumentException::class.java) { session(SafetySessionState.Missed, endedAt = now.plusSeconds(3600)) }
        assertThrows(IllegalArgumentException::class.java) { session(SafetySessionState.Completed, endedAt = now, missedObservedAt = now) }
        // A miss is observed at or after the deadline, never before it.
        assertThrows(IllegalArgumentException::class.java) { session(SafetySessionState.Missed, endedAt = now.plusSeconds(3600), missedObservedAt = now.plusSeconds(10)) }
        session(SafetySessionState.Missed, endedAt = now.plusSeconds(3600), missedObservedAt = now.plusSeconds(3600 * 9))
    }

    @Test
    fun `notes and journey labels are bounded and never blank`() {
        assertThrows(IllegalArgumentException::class.java) { session().copy(note = " ") }
        assertThrows(IllegalArgumentException::class.java) { session().copy(note = "x".repeat(SafetySession.MAX_NOTE_LENGTH + 1)) }
        session().copy(note = "x".repeat(SafetySession.MAX_NOTE_LENGTH))
        assertThrows(IllegalArgumentException::class.java) { SafetySessionKind.Journey("  ") }
        assertThrows(IllegalArgumentException::class.java) { SafetySessionKind.Journey("x".repeat(SafetySession.MAX_LABEL_LENGTH + 1)) }
    }

    // ---- alert transitions ----------------------------------------------------------------

    @Test
    fun `the alert table - Open to Acknowledged or Resolved, Acknowledged again or Resolved, nothing from Resolved`() {
        val s = SafetyAlertState.entries
        val expected = mapOf(
            SafetyAlertState.Open to setOf(SafetyAlertState.Acknowledged, SafetyAlertState.Resolved),
            SafetyAlertState.Acknowledged to setOf(SafetyAlertState.Acknowledged, SafetyAlertState.Resolved),
            SafetyAlertState.Resolved to emptySet()
        )
        s.forEach { from -> s.forEach { to ->
            assertEquals("$from -> $to", to in expected.getValue(from), SafetyAlertTransitions.canTransition(from, to))
        } }
        assertFalse(SafetyAlertTransitions.canTransition(SafetyAlertState.Resolved, SafetyAlertState.Open))
        assertFalse(SafetyAlertTransitions.canTransition(SafetyAlertState.Acknowledged, SafetyAlertState.Open))
    }

    // ---- alert invariants -------------------------------------------------------------------

    @Test
    fun `an alert's resolution fields, acknowledgements and audience are consistent`() {
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Resolved) }
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Resolved, resolvedAt = now) }
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Open, resolvedAt = now, resolution = SafetyAlertResolution.ConfirmedOkay) }
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Acknowledged) }
        // The subject cannot acknowledge their own alert, and one person acknowledges once.
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Acknowledged, acks = listOf(Acknowledgement(me, now))) }
        assertThrows(IllegalArgumentException::class.java) { alert(SafetyAlertState.Acknowledged, acks = listOf(Acknowledgement(sara, now), Acknowledgement(sara, now))) }
        // The subject is never in the audience.
        assertThrows(IllegalArgumentException::class.java) { alert(deliveries = mapOf(me to DeliveryStatus.AwaitingRemoteCapability)) }
        val ok = alert(SafetyAlertState.Resolved, acks = listOf(Acknowledgement(sara, now)), resolvedAt = now.plusSeconds(5), resolution = SafetyAlertResolution.ConfirmedOkay)
        assertTrue(ok.acknowledgedBy(sara))
        assertFalse(ok.acknowledgedBy(me))
        assertNull(alert().resolution)
    }

    @Test
    fun `identifiers reject blanks`() {
        assertThrows(IllegalArgumentException::class.java) { SafetySessionId("") }
        assertThrows(IllegalArgumentException::class.java) { SafetyAlertId(" ") }
    }

    // ---- retention -------------------------------------------------------------------------

    @Test
    fun `retention keeps what is open, drops what ended long ago, and keeps a session its alert refers to`() {
        val policy = SafetyRetentionPolicy(keepEndedFor = Duration.ofDays(7), maxRecords = 50)
        val old = now.minus(Duration.ofDays(8))
        val recent = now.minus(Duration.ofDays(1))
        val active = session()
        val oldCompleted = SafetySession(SafetySessionId("old"), me, circle, SafetySessionKind.CheckIn, null, old.minusSeconds(60), old.plusSeconds(60), SafetySessionState.Completed, old)
        val recentCompleted = SafetySession(SafetySessionId("recent"), me, circle, SafetySessionKind.CheckIn, null, recent.minusSeconds(60), recent.plusSeconds(60), SafetySessionState.Completed, recent)
        val oldMissed = SafetySession(SafetySessionId("missed"), me, circle, SafetySessionKind.CheckIn, null, old.minusSeconds(60), old, SafetySessionState.Missed, old, old.plusSeconds(1))
        val openMissedAlert = SafetyAlert(SafetyAlertId("open"), me, circle, SafetyAlertCause.MissedCheckIn(oldMissed.id), old)
        val oldResolved = SafetyAlert(SafetyAlertId("gone"), me, circle, SafetyAlertCause.HelpRequested, old.minusSeconds(60), SafetyAlertState.Resolved, emptyList(), old, SafetyAlertResolution.Withdrawn)

        val (sessions, alerts) = policy.apply(listOf(active, oldCompleted, recentCompleted, oldMissed), listOf(openMissedAlert, oldResolved), now)
        assertEquals(setOf(active.id, recentCompleted.id, oldMissed.id), sessions.map { it.id }.toSet())
        assertEquals(listOf(openMissedAlert.id), alerts.map { it.id })
    }

    @Test
    fun `a missed session goes with its alert - by age or by the cap - so nothing can be re-raised`() {
        val policy = SafetyRetentionPolicy(keepEndedFor = Duration.ofDays(7), maxRecords = 2)
        val missed = SafetySession(SafetySessionId("m"), me, circle, SafetySessionKind.CheckIn, null, now.minusSeconds(7200), now.minusSeconds(3600), SafetySessionState.Missed, now.minusSeconds(3600), now.minusSeconds(3500))
        val itsAlert = SafetyAlert(SafetyAlertId("m-alert"), me, circle, SafetyAlertCause.MissedCheckIn(missed.id), now.minusSeconds(3500))
        val newer = (1..2).map { i -> SafetyAlert(SafetyAlertId("h$i"), me, circle, SafetyAlertCause.HelpRequested, now.minusSeconds(100L * i)) }
        val (sessions, alerts) = policy.apply(listOf(missed), listOf(itsAlert) + newer, now)
        assertEquals(listOf("h1", "h2"), alerts.map { it.id.value })
        assertTrue(sessions.isEmpty())
        // And a Missed session with no alert at all is not kept either.
        val (orphanKept, _) = policy.apply(listOf(missed), emptyList(), now)
        assertTrue(orphanKept.isEmpty())
    }

    @Test
    fun `retention caps the record count, newest first`() {
        val policy = SafetyRetentionPolicy(keepEndedFor = Duration.ofDays(365), maxRecords = 3)
        val sessions = (1..5).map { i ->
            SafetySession(SafetySessionId("s$i"), me, circle, SafetySessionKind.CheckIn, null, now.minusSeconds(i * 100L), now.plusSeconds(1), SafetySessionState.Completed, now.minusSeconds(i * 10L))
        }
        val (kept, _) = policy.apply(sessions, emptyList(), now)
        assertEquals(listOf("s1", "s2", "s3"), kept.map { it.id.value })
    }
}
