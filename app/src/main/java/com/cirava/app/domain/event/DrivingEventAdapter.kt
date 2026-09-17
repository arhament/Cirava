package com.cirava.app.domain.event

import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.identity.AccountId
import java.util.UUID
import javax.inject.Inject

/**
 * Turns a driving audit event into the event it means for one person, or none.
 *
 * Addressing (docs/adr/0025): only the people a *driving grant* allows — the active
 * members of the circle the subject chose, read from the repositories *now* — hear
 * that a session started or ended. The subject never hears about their own session;
 * grant changes are the subject's own act and address nobody; an abandoned session
 * ends quietly (Cirava stopped knowing, which is not news to anyone). Nothing about
 * duration, movement or interactions is carried.
 */
class DrivingEventAdapter @Inject constructor(
    private val driving: DrivingService
) {

    suspend fun forRecipient(event: DrivingEvent, recipient: AccountId): CiravaEvent? {
        if (recipient == event.subject) return null
        val (kind, priority) = when (event) {
            is DrivingEvent.SessionStarted -> EventKind.DrivingStarted(event.sessionId) to EventPriority.Normal
            is DrivingEvent.SessionEnded ->
                if (event.state == DrivingSessionState.Completed) EventKind.DrivingEnded(event.sessionId) to EventPriority.Informational
                else return null
            is DrivingEvent.ShareGranted, is DrivingEvent.ShareRevoked -> return null
        }
        if (recipient !in driving.audienceOf(event.subject, event.at)) return null
        val circleId = driving.effectiveShare(event.subject, event.at)?.circleId ?: return null
        return CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = event.at,
            category = EventCategory.Driving,
            priority = priority,
            recipient = recipient,
            actor = event.subject,
            circleId = circleId,
            kind = kind
        )
    }
}
