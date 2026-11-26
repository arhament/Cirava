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
    Messaging,

    /**
     * The family planner (docs/adr/0044): gatherings, tasks and announcements.
     *
     * **One category, not four.** The preference codec, the channels and the quiet-hours policy
     * all key off this enum, so four near-identical planner categories would multiply a person's
     * settings for no benefit they asked for. Which kind of planner thing happened lives in
     * [EventKind], where it already belongs.
     */
    Planner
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

    /**
     * Somebody who listed this person as an emergency contact asked for help or missed a check-in
     * (recovery audit R9). The only safety event with no circle: a contact is usually not in it, and
     * naming a circle they cannot open would only lead them to a screen that correctly refuses them.
     */
    data class EmergencyContactAlert(val alertId: SafetyAlertId, val reason: com.cirava.app.domain.safety.SafetyAlertReason) : EventKind

    /**
     * The alert an emergency contact was told about is over: the person resolved it (2026-11-24). Until then a
     * contact heard that somebody asked for help and never that they were okay. No circle, as above.
     */
    data class EmergencyContactAlertResolved(val alertId: SafetyAlertId) : EventKind

    /**
     * Somebody asked this person to be their emergency contact (recovery audit R10). Not an alert and
     * never urgent: a question waiting for an answer. Like the alert above, it has no circle.
     */
    data class EmergencyContactRequested(val contactId: com.cirava.app.domain.safety.EmergencyContactId) : EventKind

    /** A watched journey left its route (docs/adr/0047). Important, never Urgent: information, not a verdict. */
    data class RouteDeviation(val alertId: SafetyAlertId) : EventKind

    // Driving (docs/adr/0023): to the people a driving grant allows. Identifiers only; never a duration, speed or place.
    data class DrivingStarted(val sessionId: DrivingSessionId) : EventKind
    data class DrivingEnded(val sessionId: DrivingSessionId) : EventKind

    val isSafety: Boolean
        get() = this is SafetySessionStarted || this is SafetySessionCompleted || this is SafetySessionCancelled ||
            this is CheckInMissed || this is HelpRequested || this is SafetyAlertAcknowledged || this is SafetyAlertResolved ||
            this is EmergencyContactAlert || this is EmergencyContactAlertResolved || this is EmergencyContactRequested || this is RouteDeviation

    // Messaging (docs/adr/0030): identifiers only — never a body, never a name.
    data class MessageReceived(val conversationId: ConversationId, val messageId: MessageId) : EventKind
    data class ConversationStarted(val conversationId: ConversationId) : EventKind

    val isDriving: Boolean
        get() = this is DrivingStarted || this is DrivingEnded

    val isMessaging: Boolean
        get() = this is MessageReceived || this is ConversationStarted

    // Planner (docs/adr/0044): identifiers only — never a title, a venue, or an announcement's words.
    data class GatheringInvited(val gatheringId: com.cirava.app.domain.planner.GatheringId) : EventKind
    data class GatheringChanged(val gatheringId: com.cirava.app.domain.planner.GatheringId) : EventKind
    data class GatheringCancelled(val gatheringId: com.cirava.app.domain.planner.GatheringId) : EventKind

    /** The reminder before a gathering; the only planner event that is scheduled rather than caused. */
    data class GatheringStartingSoon(val gatheringId: com.cirava.app.domain.planner.GatheringId) : EventKind

    data class TaskAssigned(val taskId: com.cirava.app.domain.planner.TaskId) : EventKind
    data object AnnouncementPosted : EventKind

    /** An automation ran: a reminder the person asked for, or something a circle's rule tells them. A personal rule has no circle. */
    data class AutomationFired(val automationId: String) : EventKind

    val isPlanner: Boolean
        get() = this is GatheringInvited || this is GatheringChanged || this is GatheringCancelled ||
            this is GatheringStartingSoon || this is TaskAssigned || this is AnnouncementPosted || this is AutomationFired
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
        require(priority != EventPriority.Urgent || (category == EventCategory.Safety && (kind is EventKind.CheckInMissed || kind is EventKind.HelpRequested || kind is EventKind.EmergencyContactAlert))) {
            "Urgent is reserved for a missed check-in or a request for help, to the circle or to a contact"
        }
        // A direct conversation has no circle; every other non-security event names its circle.
        require(category == EventCategory.Security || category == EventCategory.Messaging || kind is EventKind.EmergencyContactAlert || kind is EventKind.EmergencyContactAlertResolved || kind is EventKind.EmergencyContactRequested || kind is EventKind.AutomationFired || circleId != null) {
            "circle, location, safety and driving events name their circle"
        }
    }

    /**
     * The identity used for deduplication: what happened, to whom, in which circle, by
     * whom. Two events with the same key inside the dedup window are one notification.
     * Distinct kinds never collapse, whatever their text.
     */
    val dedupKey: String
        get() = listOf(kind::class.simpleName, kind.toString(), circleId?.value ?: "-", recipient.value, actor?.value ?: "-").joinToString("|")

    /**
     * The alert this event tells somebody about, whichever way it reached them: through the circle, or as the
     * person's emergency contact. Somebody who is both hears of one alert twice otherwise (found 2026-11-24).
     */
    val alertId: SafetyAlertId?
        get() = when (val k = kind) {
            is EventKind.CheckInMissed -> k.alertId
            is EventKind.HelpRequested -> k.alertId
            is EventKind.RouteDeviation -> k.alertId
            is EventKind.EmergencyContactAlert -> k.alertId
            else -> null
        }

    /** Where it sits in the tray: one place per alert, so a second way of hearing it replaces the first, silently. */
    val trayKey: String
        get() = alertId?.let { "alert:" + it.value } ?: id.value
}
