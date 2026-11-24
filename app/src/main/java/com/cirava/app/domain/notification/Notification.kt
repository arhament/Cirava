package com.cirava.app.domain.notification

import com.cirava.app.core.text.plural
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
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
enum class NotificationChannelKind(val id: String, @androidx.annotation.StringRes val title: Int, @androidx.annotation.StringRes val description: Int) {
    General("cirava.general", R.string.notification_channel_general, R.string.notification_channel_general_description),
    Important("cirava.important", R.string.notification_channel_important, R.string.notification_channel_important_description),
    Security("cirava.security", R.string.notification_channel_security, R.string.notification_channel_security_description),

    /** Separate so a person can give it its own sound and it can never be muted together with routine activity (docs/adr/0022). */
    Safety("cirava.safety", R.string.notification_channel_safety, R.string.notification_channel_safety_description)
}

/**
 * What is actually posted: the decision to communicate an event, rendered as
 * lock-screen-safe text with a typed target. Distinct from the event by design.
 */
data class Notification(
    val event: CiravaEvent,
    val channel: NotificationChannelKind,
    val target: NotificationTarget,
    val title: UiText,
    val text: UiText,
    /** What the lock screen may show. Never names a circle or a person. */
    val publicText: UiText,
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
        val circle: Any = circleName ?: res(R.string.notification_id_a_circle)
        val (title, text) = when (val kind = event.kind) {
            EventKind.InvitationReceived -> res(R.string.notification_kind_invitation_received) to res(R.string.notification_kind_someone_invited_you_to_join, circle)
            EventKind.MemberJoined -> res(R.string.notification_kind_member_joined, circle) to res(R.string.notification_kind_a_new_member_accepted_an)
            EventKind.MembershipConfirmed -> res(R.string.notification_kind_membership_confirmed) to res(R.string.notification_kind_your_membership_of_is_now, circle)
            EventKind.MemberLeft -> res(R.string.notification_kind_member_left, circle) to res(R.string.notification_kind_a_member_left_the_circle)
            is EventKind.RoleChanged -> res(R.string.notification_kind_role_changed) to res(R.string.notification_kind_you_re_now_in, role(kind.to.name), circle)
            EventKind.OwnershipReceived -> res(R.string.notification_kind_ownership_received, circle) to res(R.string.notification_kind_ownership_was_handed_to_you)
            EventKind.RemovedFromCircle -> res(R.string.notification_kind_removed_from_circle, circle) to res(R.string.notification_kind_you_re_no_longer_a)
            EventKind.CircleDissolved -> res(R.string.notification_kind_circle_dissolved, circle) to res(R.string.notification_kind_nothing_in_it_is_shared)
            EventKind.CircleExpired -> res(R.string.notification_kind_circle_expired, circle) to res(R.string.notification_kind_it_reached_the_end_it)
            EventKind.LocationShareGranted -> res(R.string.notification_kind_location_share_granted) to res(R.string.notification_kind_in_you_can_see_it, circle)
            EventKind.LocationShareRevoked -> res(R.string.notification_kind_location_share_revoked) to res(R.string.notification_kind_in_their_location_is_no, circle)
            is EventKind.SessionEnded -> when (kind.reason) {
                SessionEndReason.Expired -> res(R.string.notification_kind_expired) to res(R.string.notification_kind_sign_in_again_to_keep)
                SessionEndReason.Revoked -> res(R.string.notification_kind_revoked) to res(R.string.notification_kind_sign_in_again_if_this)
            }
            // Safety: relationship words only; the note, the label and any position stay in the app (docs/adr/0017, 0022).
            is EventKind.SafetySessionStarted -> res(R.string.notification_kind_safety_session_started) to res(R.string.notification_kind_in_you_ll_hear_from, circle)
            is EventKind.SafetySessionCompleted -> res(R.string.notification_kind_safety_session_completed) to res(R.string.notification_kind_in_they_confirmed_before_their, circle)
            is EventKind.SafetySessionCancelled -> res(R.string.notification_kind_safety_session_cancelled) to res(R.string.notification_kind_in_nothing_more_is_expected, circle)
            is EventKind.CheckInMissed ->
                if (event.priority == EventPriority.Urgent) res(R.string.notification_kind_someone_didn_t_confirm_they) to res(R.string.notification_kind_in_their_check_in_time, circle)
                // To the subject. It said Cirava "can't reach $circle from this phone yet", written before
                // Phase 16, and false since: with a backend the server raises the alert itself (R15).
                // The alert screen shows, per person, whether anybody was actually told -- so this
                // sends them there instead of guessing either way.
                else res(R.string.notification_kind_your_check_in_time_passed) to res(R.string.notification_kind_you_didn_t_confirm_in, circle)
            is EventKind.HelpRequested -> res(R.string.notification_kind_help_requested) to res(R.string.notification_kind_in_open_cirava_to_see, circle)
            is EventKind.SafetyAlertAcknowledged -> res(R.string.notification_kind_safety_alert_acknowledged) to res(R.string.notification_kind_a_member_of_acknowledged_it, circle)
            is EventKind.SafetyAlertResolved -> res(R.string.notification_kind_safety_alert_resolved) to res(R.string.notification_kind_in_they_resolved_their_alert, circle)
            // To an emergency contact (R9): no circle, no name -- Cirava has neither to give them --
            // and never a claim that anybody else has been reached.
            is EventKind.EmergencyContactAlert -> when (kind.reason) {
                SafetyAlertReason.MissedCheckIn -> res(R.string.notification_kind_missed_check_in) to res(R.string.notification_kind_you_re_one_of_their)
                SafetyAlertReason.HelpRequested -> res(R.string.notification_kind_help_requested_2) to res(R.string.notification_kind_you_re_one_of_their_2)
                SafetyAlertReason.RouteDeviation -> res(R.string.notification_kind_route_deviation) to res(R.string.notification_kind_you_re_one_of_their_3)
            }
            is EventKind.EmergencyContactAlertResolved -> res(R.string.notification_kind_contact_alert_resolved) to res(R.string.notification_kind_contact_alert_resolved_text)
            is EventKind.EmergencyContactRequested -> res(R.string.notification_kind_contact_requested) to res(R.string.notification_kind_contact_requested_text)
            // Route deviation (docs/adr/0047). To the subject (no actor): what happened and that the
            // circle was asked to look, with the way to say they're fine. To the circle: information,
            // explicitly not a verdict -- a detour is not an emergency.
            is EventKind.RouteDeviation ->
                if (event.actor == null) res(R.string.notification_kind_you_re_off_your_route) to res(R.string.notification_kind_may_be_told_you_ve, circle)
                else res(R.string.notification_kind_someone_is_off_their_route) to res(R.string.notification_kind_in_they_ve_gone_well, circle)
            // Driving: the fact and the circle, never a duration, a speed or a place (docs/adr/0025).
            is EventKind.DrivingStarted -> res(R.string.notification_kind_driving_started) to res(R.string.notification_kind_in_they_chose_to_let, circle)
            is EventKind.DrivingEnded -> res(R.string.notification_kind_driving_ended) to res(R.string.notification_kind_in, circle)
            // Messaging (docs/adr/0030): the fact and the place, never the body, never the sender.
            is EventKind.MessageReceived -> res(R.string.notification_kind_message_received) to (if (event.circleId != null) res(R.string.notification_kind_in, circle) else res(R.string.notification_kind_in_a_private_conversation))
            is EventKind.ConversationStarted -> res(R.string.notification_kind_conversation_started) to (if (event.circleId != null) res(R.string.notification_kind_in, circle) else res(R.string.notification_kind_a_private_conversation))

            // Planner (docs/adr/0044). The identifier travels in the target; no title, venue or
            // wording is ever in a notification, because a lock screen is not an authorized surface.
            is EventKind.GatheringInvited -> res(R.string.notification_kind_gathering_invited) to res(R.string.notification_kind_a_gathering_in, circle)
            is EventKind.GatheringChanged -> res(R.string.notification_kind_gathering_changed) to res(R.string.notification_kind_something_you_re_invited_to, circle)
            is EventKind.GatheringCancelled -> res(R.string.notification_kind_gathering_cancelled) to res(R.string.notification_kind_something_in_is_no_longer, circle)
            is EventKind.GatheringStartingSoon -> res(R.string.notification_kind_gathering_starting_soon) to res(R.string.notification_kind_a_gathering_in_is_about, circle)
            is EventKind.TaskAssigned -> res(R.string.notification_kind_task_assigned) to res(R.string.notification_kind_someone_in_asked_you_to, circle)
            // Which rule, and what it watches, stay in the app: "Mum left the hospital" is not for a lock screen.
            is EventKind.AutomationFired -> res(R.string.notification_kind_automation_fired) to
                (if (event.circleId == null) res(R.string.notification_kind_automation_fired_text) else res(R.string.notification_kind_automation_fired_in, circle))
            EventKind.AnnouncementPosted -> res(R.string.notification_kind_announcement_posted, circle) to res(R.string.notification_kind_someone_posted_an_announcement)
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
            // The notice itself, in its own circle's list, rather than Today's summary of everything.
            EventKind.AnnouncementPosted -> event.circleId?.let { NotificationTarget.OpenAnnouncements(it) } ?: NotificationTarget.OpenPlanner
            is EventKind.AutomationFired -> NotificationTarget.OpenAutomations
            else -> NotificationTarget.OpenPlanner
        }
        EventCategory.Safety -> when (val kind = event.kind) {
            is EventKind.CheckInMissed -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.HelpRequested -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.SafetyAlertAcknowledged -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.SafetyAlertResolved -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            is EventKind.EmergencyContactAlert -> NotificationTarget.OpenEmergencyContacts
            is EventKind.EmergencyContactAlertResolved -> NotificationTarget.OpenEmergencyContacts
            is EventKind.EmergencyContactRequested -> NotificationTarget.OpenEmergencyContacts
            is EventKind.RouteDeviation -> NotificationTarget.OpenSafetyAlert(kind.alertId)
            else -> NotificationTarget.OpenSafety
        }
    }

    fun publicText(category: EventCategory, priority: EventPriority = EventPriority.Normal): UiText = when (category) {
        EventCategory.Circle -> res(R.string.notification_public_text_circle)
        EventCategory.Location -> res(R.string.notification_public_text_location)
        EventCategory.Security -> res(R.string.notification_public_text_security)
        EventCategory.Safety ->
            if (priority >= EventPriority.Important) res(R.string.notification_public_text_a_safety_alert_needs_your) else res(R.string.notification_public_text_safety_activity_in_one_of)
        EventCategory.Driving -> res(R.string.notification_public_text_driving)
        EventCategory.Messaging -> res(R.string.notification_public_text_messaging)
        // The lock screen learns that the plans changed, and nothing about what they are.
        EventCategory.Planner -> res(R.string.notification_public_text_planner)
    }

    fun groupSummary(count: Int, circleName: String?): UiText =
        plural(R.plurals.notification_group_summary, count, count, circleName ?: res(R.string.notification_id_a_circle))

    /** A conversation's summary never counts messages by content, only by number. */
    fun conversationSummary(count: Int, circleName: String?): UiText =
        plural(R.plurals.notification_conversation_summary, count, count, circleName ?: res(R.string.notification_a_conversation))

    private fun role(name: String): UiText = when (name) {
        "Owner" -> res(R.string.notification_role_the_owner)
        "Admin" -> res(R.string.notification_role_an_admin)
        else -> res(R.string.notification_role_else)
    }
}
