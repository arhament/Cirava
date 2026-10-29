package com.cirava.app.domain.notification

import com.cirava.app.domain.safety.SafetyAlertReason
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.event.SessionEndReason

/**
 * The three platform channels, chosen by product semantics at delivery. Channel
 * importance is fixed once created and thereafter the person's to change, so there
 * are exactly as many channels as there are distinct product meanings (docs/adr/0016).
 */
enum class NotificationChannelKind(val id: String, val title: String, val description: String) {
    General("cirava.general", "Circle activity", "Who joined, left, or changed in your circles"),
    Important("cirava.important", "Important changes", "Sharing granted or withdrawn, ownership, removal"),
    Security("cirava.security", "Security", "Your session and account"),

    /** Separate so a person can give it its own sound and it can never be muted together with routine activity (docs/adr/0022). */
    Safety("cirava.safety", "Safety alerts", "Someone asked for help or didn't confirm they're okay")
}

/**
 * What is actually posted: the decision to communicate an event, rendered as
 * lock-screen-safe text with a typed target. Distinct from the event by design.
 */
data class Notification(
    val event: CiravaEvent,
    val channel: NotificationChannelKind,
    val target: NotificationTarget,
    val title: String,
    val text: String,
    /** What the lock screen may show. Never names a circle or a person. */
    val publicText: String,
    val groupKey: String?
)

/**
 * Every sentence a notification can carry. No person is ever named (the domain has
 * no display names, and an account id is not a name); a circle is named only in the
 * unlocked text; no place, coordinate, address, token or invitation secret exists in
 * any template (docs/adr/0017).
 */
object NotificationTemplates {

    fun render(event: CiravaEvent, circleName: String?, groupKey: String?): Notification {
        val circle = circleName ?: "a circle"
        val (title, text) = when (val kind = event.kind) {
            EventKind.InvitationReceived -> "You're invited" to "Someone invited you to join $circle."
            EventKind.MemberJoined -> "Someone joined $circle" to "A new member accepted an invitation."
            EventKind.MembershipConfirmed -> "You're in" to "Your membership of $circle is now active."
            EventKind.MemberLeft -> "Someone left $circle" to "A member left the circle."
            is EventKind.RoleChanged -> "Your role changed" to "You're now ${role(kind.to.name)} in $circle."
            EventKind.OwnershipReceived -> "You now own $circle" to "Ownership was handed to you."
            EventKind.RemovedFromCircle -> "Removed from $circle" to "You're no longer a member of this circle."
            EventKind.CircleDissolved -> "$circle was dissolved" to "Nothing in it is shared any more."
            EventKind.CircleExpired -> "$circle has ended" to "It reached the end it was created with."
            EventKind.LocationShareGranted -> "Someone is sharing their location with you" to "In $circle. You can see it on the map while they choose to share."
            EventKind.LocationShareRevoked -> "Someone stopped sharing with you" to "In $circle. Their location is no longer visible to you."
            is EventKind.SessionEnded -> when (kind.reason) {
                SessionEndReason.Expired -> "Your Cirava session ended" to "Sign in again to keep using Cirava on this phone."
                SessionEndReason.Revoked -> "Your Cirava session was revoked" to "Sign in again. If this wasn't you, review your account."
            }
            // Safety: relationship words only; the note, the label and any position stay in the app (docs/adr/0017, 0022).
            is EventKind.SafetySessionStarted -> "Someone asked to be checked on" to "In $circle. You'll hear from Cirava if they don't confirm in time."
            is EventKind.SafetySessionCompleted -> "Someone is okay" to "In $circle. They confirmed before their time ran out."
            is EventKind.SafetySessionCancelled -> "A check-in was cancelled" to "In $circle. Nothing more is expected."
            is EventKind.CheckInMissed ->
                if (event.priority == EventPriority.Urgent) "Someone didn't confirm they're okay" to "In $circle. Their check-in time passed without a word. Open Cirava to see it and let them know you've seen it."
                // To the subject. It said Cirava "can't reach $circle from this phone yet", written before
                // Phase 16, and false since: with a backend the server raises the alert itself (R15).
                // The alert screen shows, per person, whether anybody was actually told -- so this
                // sends them there instead of guessing either way.
                else "Your check-in time passed" to "You didn't confirm in time. Open Cirava to see whether $circle was told, and confirm you're okay."
            is EventKind.HelpRequested -> "Someone asked for help" to "In $circle. Open Cirava to see it and let them know you've seen it."
            is EventKind.SafetyAlertAcknowledged -> "Someone has seen your alert" to "A member of $circle acknowledged it."
            is EventKind.SafetyAlertResolved -> "Someone is okay" to "In $circle. They resolved their alert."
            // To an emergency contact (R9): no circle, no name -- Cirava has neither to give them --
            // and never a claim that anybody else has been reached.
            is EventKind.EmergencyContactAlert -> when (kind.reason) {
                SafetyAlertReason.MissedCheckIn -> "Someone who listed you didn't confirm they're okay" to "You're one of their emergency contacts. Their check-in time passed. Open Cirava to see it."
                SafetyAlertReason.HelpRequested -> "Someone who listed you asked for help" to "You're one of their emergency contacts. Open Cirava to see it, and try to reach them."
                SafetyAlertReason.RouteDeviation -> "Someone who listed you is off their route" to "You're one of their emergency contacts. They've gone well off the way they set out. They may be fine — open Cirava to see it."
            }
            // Route deviation (docs/adr/0047). To the subject (no actor): what happened and that the
            // circle was asked to look, with the way to say they're fine. To the circle: information,
            // explicitly not a verdict -- a detour is not an emergency.
            is EventKind.RouteDeviation ->
                if (event.actor == null) "You're off your route" to "$circle may be told you've gone well off the way you set out. If you're okay, say so in Cirava."
                else "Someone is off their route" to "In $circle. They've gone well off the way they set out. They may be fine — open Cirava to see it."
            // Driving: the fact and the circle, never a duration, a speed or a place (docs/adr/0025).
            is EventKind.DrivingStarted -> "Someone started driving mode" to "In $circle. They chose to let this circle know."
            is EventKind.DrivingEnded -> "Someone ended driving mode" to "In $circle."
            // Messaging (docs/adr/0030): the fact and the place, never the body, never the sender.
            is EventKind.MessageReceived -> "New message" to (if (event.circleId != null) "In $circle." else "In a private conversation.")
            is EventKind.ConversationStarted -> "Someone started a conversation with you" to (if (event.circleId != null) "In $circle." else "A private conversation.")

            // Planner (docs/adr/0044). The identifier travels in the target; no title, venue or
            // wording is ever in a notification, because a lock screen is not an authorized surface.
            is EventKind.GatheringInvited -> "You're invited to something" to "A gathering in $circle."
            is EventKind.GatheringChanged -> "A gathering changed" to "Something you're invited to in $circle was updated."
            is EventKind.GatheringCancelled -> "A gathering was called off" to "Something in $circle is no longer happening."
            is EventKind.GatheringStartingSoon -> "Starting soon" to "A gathering in $circle is about to start."
            is EventKind.TaskAssigned -> "A task for you" to "Someone in $circle asked you to do something."
            EventKind.AnnouncementPosted -> "A note for $circle" to "Someone posted an announcement."
        }
        return Notification(
            event = event,
            channel = channelFor(event),
            target = targetFor(event),
            title = title,
            text = text,
            publicText = publicText(event.category, event.priority),
            groupKey = groupKey
        )
    }

    fun channelFor(event: CiravaEvent): NotificationChannelKind = when {
        event.category == EventCategory.Security -> NotificationChannelKind.Security
        // Alerts (urgent to the audience, important to the subject) have their own channel; routine safety activity is circle activity.
        event.category == EventCategory.Safety && event.priority >= EventPriority.Important -> NotificationChannelKind.Safety
        event.priority == EventPriority.Important -> NotificationChannelKind.Important
        else -> NotificationChannelKind.General
    }

    fun targetFor(event: CiravaEvent): NotificationTarget = when (event.category) {
        EventCategory.Circle -> NotificationTarget.OpenCircle(event.circleId!!)
        EventCategory.Location -> NotificationTarget.OpenLocationSharing
        EventCategory.Security -> NotificationTarget.OpenSession
        EventCategory.Driving -> NotificationTarget.OpenDriving
        EventCategory.Messaging -> when (val kind = event.kind) {
            is EventKind.MessageReceived -> NotificationTarget.OpenConversation(kind.conversationId)
            is EventKind.ConversationStarted -> NotificationTarget.OpenConversation(kind.conversationId)
            else -> NotificationTarget.OpenNotificationSettings
        }
        // The gathering's own id where there is one, so a tap re-authorizes ViewGathering on
        // *that* gathering rather than dropping the person on a list.
        EventCategory.Planner -> when (val kind = event.kind) {
            is EventKind.GatheringInvited -> NotificationTarget.OpenGathering(kind.gatheringId)
            is EventKind.GatheringChanged -> NotificationTarget.OpenGathering(kind.gatheringId)
            is EventKind.GatheringCancelled -> NotificationTarget.OpenGathering(kind.gatheringId)
            is EventKind.GatheringStartingSoon -> NotificationTarget.OpenGathering(kind.gatheringId)
            else -> NotificationTarget.OpenPlanner
        }
        EventCategory.Safety -> when (val kind = event.kind) {
            is EventKind.CheckInMissed -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.HelpRequested -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.SafetyAlertAcknowledged -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.SafetyAlertResolved -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.EmergencyContactAlert -> NotificationTarget.OpenEmergencyContacts
            is EventKind.RouteDeviation -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            else -> NotificationTarget.OpenSafety
        }
    }

    fun publicText(category: EventCategory, priority: EventPriority = EventPriority.Normal): String = when (category) {
        EventCategory.Circle -> "New activity in one of your circles"
        EventCategory.Location -> "A location-sharing change"
        EventCategory.Security -> "A Cirava security notice"
        EventCategory.Safety ->
            if (priority >= EventPriority.Important) "A safety alert needs your attention" else "Safety activity in one of your circles"
        EventCategory.Driving -> "Driving activity in one of your circles"
        EventCategory.Messaging -> "New Cirava message"
        // The lock screen learns that the plans changed, and nothing about what they are.
        EventCategory.Planner -> "An update to your circle's plans"
    }

    fun groupSummary(count: Int, circleName: String?): String =
        "$count updates in ${circleName ?: "a circle"}"

    /** A conversation's summary never counts messages by content, only by number. */
    fun conversationSummary(count: Int, circleName: String?): String =
        "$count new messages in ${circleName ?: "a conversation"}"

    private fun role(name: String): String = when (name) {
        "Owner" -> "the owner"
        "Admin" -> "an admin"
        else -> "a member"
    }
}
