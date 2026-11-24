package com.cirava.app.domain.notification

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.safety.SafetyAlertId

/**
 * Where a notification leads. Typed, so no route string lives in delivery code, and
 * carrying an identifier only — never content, never a credential. Tapping re-checks
 * authorization at that moment (docs/adr/0018); a target is not a token.
 */
sealed interface NotificationTarget {
    data class OpenCircle(val circleId: CircleId) : NotificationTarget
    data object OpenLocationSharing : NotificationTarget
    data object OpenSession : NotificationTarget
    data object OpenNotificationSettings : NotificationTarget
    data object OpenSafety : NotificationTarget

    /** The emergency-contact screen, where alerts that reached this person as somebody's contact are listed (R9). */
    data object OpenEmergencyContacts : NotificationTarget
    data object OpenDriving : NotificationTarget

    /** Re-authorized as `ViewSafety` on the alert's audience and subject at tap time (docs/adr/0018, 0019). */
    data class OpenSafetyAlert(val alertId: SafetyAlertId) : NotificationTarget

    /** Re-authorized as `ViewConversation` on the current membership at tap time (docs/adr/0028). */
    data class OpenConversation(val conversationId: ConversationId) : NotificationTarget

    /** The planner's front door (docs/adr/0044). */
    data object OpenPlanner : NotificationTarget

    /**
     * One gathering, re-authorized as `ViewGathering` at tap time. An invite-only gathering
     * somebody was later removed from is not opened by a notification they still have.
     */
    data class OpenGathering(val gatheringId: com.cirava.app.domain.planner.GatheringId) : NotificationTarget

    /**
     * One circle's announcements, re-authorized as membership of that circle at tap time. Its own
     * target because "someone posted a notice" opened Today, where the notice is one line among many.
     */
    data class OpenAnnouncements(val circleId: CircleId) : NotificationTarget

    /** The person's automations; what each did is read there, through the authorised routes. */
    data object OpenAutomations : NotificationTarget
}

/**
 * The one place a target becomes two strings and back. Anything unrecognised decodes
 * to `null`, which the host treats as "open the app normally".
 */
object NotificationTargetCodec {
    const val KEY_TYPE = "cirava.target.type"
    const val KEY_ID = "cirava.target.id"

    fun encode(target: NotificationTarget): Pair<String, String?> = when (target) {
        is NotificationTarget.OpenCircle -> "circle" to target.circleId.value
        NotificationTarget.OpenLocationSharing -> "location" to null
        NotificationTarget.OpenSession -> "session" to null
        NotificationTarget.OpenNotificationSettings -> "notifications" to null
        NotificationTarget.OpenSafety -> "safety" to null
        NotificationTarget.OpenEmergencyContacts -> "emergency-contacts" to null
        NotificationTarget.OpenDriving -> "driving" to null
        is NotificationTarget.OpenSafetyAlert -> "safety-alert" to target.alertId.value
        is NotificationTarget.OpenConversation -> "conversation" to target.conversationId.value
        NotificationTarget.OpenPlanner -> "planner" to null
        is NotificationTarget.OpenGathering -> "gathering" to target.gatheringId.value
        is NotificationTarget.OpenAnnouncements -> "announcements" to target.circleId.value
        NotificationTarget.OpenAutomations -> "automations" to null
    }

    fun decode(type: String?, id: String?): NotificationTarget? = when (type) {
        "circle" -> id?.takeIf { it.isNotBlank() }?.let { NotificationTarget.OpenCircle(CircleId(it)) }
        "location" -> NotificationTarget.OpenLocationSharing
        "emergency-contacts" -> NotificationTarget.OpenEmergencyContacts
        "session" -> NotificationTarget.OpenSession
        "notifications" -> NotificationTarget.OpenNotificationSettings
        "safety" -> NotificationTarget.OpenSafety
        "driving" -> NotificationTarget.OpenDriving
        "safety-alert" -> id?.takeIf { it.isNotBlank() }?.let { NotificationTarget.OpenSafetyAlert(SafetyAlertId(it)) }
        "conversation" -> id?.takeIf { it.isNotBlank() }?.let { NotificationTarget.OpenConversation(ConversationId(it)) }
        "planner" -> NotificationTarget.OpenPlanner
        "gathering" -> id?.takeIf { it.isNotBlank() }?.let {
            NotificationTarget.OpenGathering(com.cirava.app.domain.planner.GatheringId(it))
        }
        "announcements" -> id?.takeIf { it.isNotBlank() }?.let { NotificationTarget.OpenAnnouncements(CircleId(it)) }
        "automations" -> NotificationTarget.OpenAutomations
        else -> null
    }
}

/** What the host does with a tapped target once authorization has been re-checked. */
sealed interface TargetResolution {
    data class Navigate(val target: NotificationTarget) : TargetResolution

    /** Signed out, expired, revoked: the auth graph is the only honest place; the target is dropped. */
    data object RequiresSignIn : TargetResolution

    /** The person may no longer see what the notification referred to. Shown as such, never as stale content. */
    data object Unavailable : TargetResolution
}
