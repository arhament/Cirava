package com.cirava.app.domain.event

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class EventId(val value: String)

/** Only categories with a real producer exist (docs/adr/0016). */
enum class EventCategory {
    Circle,
    Location,
    Security
}

/**
 * Product importance, not Android importance. The mapping to a channel happens at
 * delivery; a producer chooses one of these by what the event *means*, never by how
 * loud it should be. `Urgent` arrives with the safety phase and its bypass policy.
 */
enum class EventPriority {
    Informational,
    Normal,
    Important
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
        require(category == EventCategory.Security || circleId != null) { "circle and location events name their circle" }
    }

    /**
     * The identity used for deduplication: what happened, to whom, in which circle, by
     * whom. Two events with the same key inside the dedup window are one notification.
     * Distinct kinds never collapse, whatever their text.
     */
    val dedupKey: String
        get() = listOf(kind::class.simpleName, kind.toString(), circleId?.value ?: "-", recipient.value, actor?.value ?: "-").joinToString("|")
}
