package com.cirava.app.domain.notification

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
    Security("cirava.security", "Security", "Your session and account")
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
        }
        return Notification(
            event = event,
            channel = channelFor(event),
            target = targetFor(event),
            title = title,
            text = text,
            publicText = publicText(event.category),
            groupKey = groupKey
        )
    }

    fun channelFor(event: CiravaEvent): NotificationChannelKind = when {
        event.category == EventCategory.Security -> NotificationChannelKind.Security
        event.priority == EventPriority.Important -> NotificationChannelKind.Important
        else -> NotificationChannelKind.General
    }

    fun targetFor(event: CiravaEvent): NotificationTarget = when (event.category) {
        EventCategory.Circle -> NotificationTarget.OpenCircle(event.circleId!!)
        EventCategory.Location -> NotificationTarget.OpenLocationSharing
        EventCategory.Security -> NotificationTarget.OpenSession
    }

    fun publicText(category: EventCategory): String = when (category) {
        EventCategory.Circle -> "New activity in one of your circles"
        EventCategory.Location -> "A location-sharing change"
        EventCategory.Security -> "A Cirava security notice"
    }

    fun groupSummary(count: Int, circleName: String?): String =
        "$count updates in ${circleName ?: "a circle"}"

    private fun role(name: String): String = when (name) {
        "Owner" -> "the owner"
        "Admin" -> "an admin"
        else -> "a member"
    }
}
