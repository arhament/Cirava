package com.cirava.app.domain.event

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetySessionId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** The addressing rules for safety events (docs/adr/0022), one line per rule. */
class SafetyEventAdapterTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val circle = CircleId("c1")
    private val subject = AccountId("acct_subject")
    private val sara = AccountId("acct_sara")
    private val removed = AccountId("acct_removed")
    private val outsider = AccountId("acct_outsider")
    private val sessionId = SafetySessionId("s1")
    private val alertId = SafetyAlertId("a1")

    private val repo = LocalCircleRepository()
    private val adapter = SafetyEventAdapter(repo)

    private suspend fun seed() {
        repo.saveMembership(Membership(circle, subject, Role.Member, MembershipState.Active, now, now))
        repo.saveMembership(Membership(circle, sara, Role.Owner, MembershipState.Active, now, now))
        repo.saveMembership(Membership(circle, removed, Role.Admin, MembershipState.Removed, now, now))
    }

    @Test
    fun `the audience hears every session and alert event, at the priority the event means`() = runTest {
        seed()
        val expectations = listOf(
            SafetyEvent.SessionStarted(subject, circle, now, sessionId) to (EventKind.SafetySessionStarted(sessionId) to EventPriority.Normal),
            SafetyEvent.SessionCompleted(subject, circle, now, sessionId) to (EventKind.SafetySessionCompleted(sessionId) to EventPriority.Informational),
            SafetyEvent.SessionCancelled(subject, circle, now, sessionId) to (EventKind.SafetySessionCancelled(sessionId) to EventPriority.Informational),
            SafetyEvent.SessionMissed(subject, circle, now, sessionId, alertId, now.minusSeconds(60)) to (EventKind.CheckInMissed(alertId) to EventPriority.Urgent),
            SafetyEvent.HelpRequested(subject, circle, now, alertId) to (EventKind.HelpRequested(alertId) to EventPriority.Urgent),
            SafetyEvent.AlertResolved(subject, circle, now, alertId, SafetyAlertResolution.ConfirmedOkay) to (EventKind.SafetyAlertResolved(alertId) to EventPriority.Normal)
        )
        expectations.forEach { (event, expected) ->
            val e = adapter.forRecipient(event, sara)!!
            assertEquals(expected.first, e.kind)
            assertEquals(expected.second, e.priority)
            assertEquals(EventCategory.Safety, e.category)
            assertEquals(subject, e.actor)
            assertEquals(circle, e.circleId)
            assertEquals(sara, e.recipient)
        }
        // An acknowledgement is for the subject; the rest of the audience sees it on the alert.
        assertNull(adapter.forRecipient(SafetyEvent.AlertAcknowledged(subject, circle, now, alertId, sara), sara))
    }

    @Test
    fun `the subject hears only that their deadline passed and that someone has seen their alert`() = runTest {
        seed()
        val missed = adapter.forRecipient(SafetyEvent.SessionMissed(subject, circle, now, sessionId, alertId, now.minusSeconds(60)), subject)!!
        assertEquals(EventKind.CheckInMissed(alertId), missed.kind)
        assertEquals(EventPriority.Important, missed.priority)
        assertNull(missed.actor)

        val acked = adapter.forRecipient(SafetyEvent.AlertAcknowledged(subject, circle, now, alertId, sara), subject)!!
        assertEquals(EventKind.SafetyAlertAcknowledged(alertId), acked.kind)
        assertEquals(EventPriority.Important, acked.priority)
        assertEquals(sara, acked.actor)

        listOf(
            SafetyEvent.SessionStarted(subject, circle, now, sessionId),
            SafetyEvent.SessionCompleted(subject, circle, now, sessionId),
            SafetyEvent.SessionCancelled(subject, circle, now, sessionId),
            SafetyEvent.HelpRequested(subject, circle, now, alertId),
            SafetyEvent.AlertResolved(subject, circle, now, alertId, SafetyAlertResolution.Withdrawn)
        ).forEach { assertNull("$it", adapter.forRecipient(it, subject)) }
    }

    @Test
    fun `a removed member and an outsider are never addressed, whatever the event`() = runTest {
        seed()
        listOf(
            SafetyEvent.SessionStarted(subject, circle, now, sessionId),
            SafetyEvent.SessionMissed(subject, circle, now, sessionId, alertId, now),
            SafetyEvent.HelpRequested(subject, circle, now, alertId),
            SafetyEvent.AlertResolved(subject, circle, now, alertId, SafetyAlertResolution.ConfirmedOkay)
        ).forEach { event ->
            assertNull("$event", adapter.forRecipient(event, removed))
            assertNull("$event", adapter.forRecipient(event, outsider))
        }
    }

    @Test
    fun `urgency is exactly the two alert kinds reaching their audience - the model refuses anything else`() {
        val ok = CiravaEvent(EventId("e"), now, EventCategory.Safety, EventPriority.Urgent, sara, subject, circle, EventKind.HelpRequested(alertId))
        assertEquals(EventPriority.Urgent, ok.priority)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("e"), now, EventCategory.Safety, EventPriority.Urgent, sara, subject, circle, EventKind.SafetySessionStarted(sessionId))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("e"), now, EventCategory.Circle, EventPriority.Urgent, sara, subject, circle, EventKind.MemberJoined)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("e"), now, EventCategory.Circle, EventPriority.Normal, sara, subject, circle, EventKind.HelpRequested(alertId))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("e"), now, EventCategory.Safety, EventPriority.Normal, sara, subject, null, EventKind.SafetySessionStarted(sessionId))
        }
    }
}
