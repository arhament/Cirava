package com.cirava.app.domain.event

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetySessionId
import java.time.Instant

@JvmInline
value class EventId(val value: String)

/** Only categories with a real producer exist (docs/adr/0016, 0022). */
enum class EventCategory {
    Circle,
    Location,
    Security,
    Safety,
    Driving,

    /** A conversation (docs/adr/0030). Names its circle only when the conversation has one. */
    Messaging
}

/**
 * Product importance, not Android importance. The mapping to a channel happens at
 * delivery; a producer chooses one of these by what the event *means*, never by how
 * loud it should be.
 *
 * `Urgent` is reserved for a safety alert addressed to its audience — someone asked for
 * help, or did not confirm by the time they asked to be checked on. It crosses quiet
 * hours and the attention budget and has no switch; it is still deduplicated and
 * still becomes an in-app line when the person is looking (docs/adr/0022).
 */
enum class EventPriority {
    Informational,
    Normal,
    Important,
    Urgent
}

/**
 * What happened, from the recipient's point of view. Every kind here has a producer in
 * the current app; nothing is speculative.
 */
sealed interface EventKind {
    data object InvitationReceived : EventKind
    data object MemberJoined : EventKind
    data object MembershipConfirmed : EventKind
    data object MemberLeft : EventKind
    data class RoleChanged(val from: Role, val to: Role) : EventKind
    data object OwnershipReceived : EventKind
    data object RemovedFromCircle : EventKind
    data object CircleDissolved : EventKind
    data object CircleExpired : EventKind
    data object LocationShareGranted : EventKind
    data object LocationShareRevoked : EventKind
    data class SessionEnded(val reason: SessionEndReason) : EventKind

    // Safety (docs/adr/0022). Each carries the identifier the tap will re-authorize, nothing else.
    data class SafetySessionStarted(val sessionId: SafetySessionId) : EventKind
    data class SafetySessionCompleted(val sessionId: SafetySessionId) : EventKind
    data class SafetySessionCancelled(val sessionId: SafetySessionId) : EventKind
    data class CheckInMissed(val alertId: SafetyAlertId) : EventKind
    data class HelpRequested(val alertId: SafetyAlertId) : EventKind
    data class SafetyAlertAcknowledged(val alertId: SafetyAlertId) : EventKind
    data class SafetyAlertResolved(val alertId: SafetyAlertId) : EventKind

    // Driving (docs/adr/0023): to the people a driving grant allows. Identifiers only; never a duration, speed or place.
    data class DrivingStarted(val sessionId: DrivingSessionId) : EventKind
    data class DrivingEnded(val sessionId: DrivingSessionId) : EventKind

    val isSafety: Boolean
        get() = this is SafetySessionStarted || this is SafetySessionCompleted || this is SafetySessionCancelled ||
            this is CheckInMissed || this is HelpRequested || this is SafetyAlertAcknowledged || this is SafetyAlertResolved

    // Messaging (docs/adr/0030): identifiers only — never a body, never a name.
    data class MessageReceived(val conversationId: ConversationId, val messageId: MessageId) : EventKind
    data class ConversationStarted(val conversationId: ConversationId) : EventKind

    val isDriving: Boolean
        get() = this is DrivingStarted || this is DrivingEnded

    val isMessaging: Boolean
        get() = this is MessageReceived || this is ConversationStarted
}

enum class SessionEndReason {
    Expired,
    Revoked
}

/**
 * A fact, addressed to one person. Immutable: a later change is a new event, never an
 * edit of this one. Carries identifiers and enums only — no names, no positions, no
 * secrets — so it can be logged as reason codes and rendered as privacy-safe text.
 */
data class CiravaEvent(
    val id: EventId,
    val occurredAt: Instant,
    val category: EventCategory,
    val priority: EventPriority,
    val recipient: AccountId,
    val actor: AccountId?,
    val circleId: CircleId?,
    val kind: EventKind
) {
    init {
        require(actor != recipient) { "an event is never addressed to its own actor" }
        require((category == EventCategory.Security) == (kind is EventKind.SessionEnded)) {
            "Security events are session events and vice versa"
        }
        require((category == EventCategory.Safety) == kind.isSafety) { "Safety events are safety kinds and vice versa" }
        require((category == EventCategory.Driving) == kind.isDriving) { "Driving events are driving kinds and vice versa" }
        require((category == EventCategory.Messaging) == kind.isMessaging) { "Messaging events are messaging kinds and vice versa" }
        require(priority != EventPriority.Urgent || (category == EventCategory.Safety && (kind is EventKind.CheckInMissed || kind is EventKind.HelpRequested))) {
            "Urgent is reserved for a missed check-in or a request for help"
        }
        // A direct conversation has no circle; every other non-security event names its circle.
        require(category == EventCategory.Security || category == EventCategory.Messaging || circleId != null) { "circle, location, safety and driving events name their circle" }
    }

    /**
     * The identity used for deduplication: what happened, to whom, in which circle, by
     * whom. Two events with the same key inside the dedup window are one notification.
     * Distinct kinds never collapse, whatever their text.
     */
    val dedupKey: String
        get() = listOf(kind::class.simpleName, kind.toString(), circleId?.value ?: "-", recipient.value, actor?.value ?: "-").joinToString("|")
}
