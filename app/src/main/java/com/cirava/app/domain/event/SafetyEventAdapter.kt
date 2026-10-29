package com.cirava.app.domain.event

import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyEvent
import java.util.UUID
import javax.inject.Inject

/**
 * Turns a safety audit event into the event it means for one person, or none.
 *
 * Addressing rules (docs/adr/0022): the subject hears only the two facts that are
 * *about them being waited on* — that their deadline passed, and that someone in the
 * audience has seen their alert. Everyone else hears about it only while an active
 * member of the audience circle, re-read from the repository *now*, so a person
 * removed from the circle after the session started is not addressed by its end.
 * Priorities are by meaning: a request for help or a missed check-in reaching its
 * audience is the only `Urgent` there is.
 */
class SafetyEventAdapter @Inject constructor(
    private val circles: CircleRepository
) {

    suspend fun forRecipient(event: SafetyEvent, recipient: AccountId): CiravaEvent? {
        val (kind, priority, actor) = if (recipient == event.subject) {
            when (event) {
                is SafetyEvent.SessionMissed -> Triple(EventKind.CheckInMissed(event.alertId), EventPriority.Important, null)
                is SafetyEvent.AlertAcknowledged -> Triple(EventKind.SafetyAlertAcknowledged(event.alertId), EventPriority.Important, event.by)
                // Their own phone noticed; they are told so they can say they're fine (docs/adr/0047).
                is SafetyEvent.RouteDeviated -> Triple(EventKind.RouteDeviation(event.alertId), EventPriority.Important, null)
                else -> return null
            }
        } else {
            val membership = circles.getMembership(event.audience, recipient)
            if (membership?.state != MembershipState.Active) return null
            when (event) {
                is SafetyEvent.SessionStarted -> Triple(EventKind.SafetySessionStarted(event.sessionId), EventPriority.Normal, event.subject)
                is SafetyEvent.SessionCompleted -> Triple(EventKind.SafetySessionCompleted(event.sessionId), EventPriority.Informational, event.subject)
                is SafetyEvent.SessionCancelled -> Triple(EventKind.SafetySessionCancelled(event.sessionId), EventPriority.Informational, event.subject)
                is SafetyEvent.SessionMissed -> Triple(EventKind.CheckInMissed(event.alertId), EventPriority.Urgent, event.subject)
                is SafetyEvent.HelpRequested -> Triple(EventKind.HelpRequested(event.alertId), EventPriority.Urgent, event.subject)
                is SafetyEvent.AlertResolved -> Triple(EventKind.SafetyAlertResolved(event.alertId), EventPriority.Normal, event.subject)
                // Important, not Urgent: a deviation is information, not a request for help (docs/adr/0047).
                is SafetyEvent.RouteDeviated -> Triple(EventKind.RouteDeviation(event.alertId), EventPriority.Important, event.subject)
                // The subject is told; the rest of the audience sees it on the alert itself.
                is SafetyEvent.AlertAcknowledged -> return null
            }
        }
        return CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = event.at,
            category = EventCategory.Safety,
            priority = priority,
            recipient = recipient,
            actor = actor,
            circleId = event.audience,
            kind = kind
        )
    }
}
