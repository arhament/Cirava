package com.cirava.app.features.circles

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.raw
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import java.time.Duration
import java.time.Instant

/**
 * Every domain reason rendered as something a person can act on. Permission
 * explanations are the product: "why can't I?" must never be answered with a code.
 */
/** One line about freshness; [degraded] paints it as a warning, [onRetry] makes it a tap target. */
data class SyncStatusLine(val text: UiText, val degraded: Boolean, val onRetry: (() -> Unit)?)

internal object CircleCopy {
    /** How the circle list stands relative to the server (docs/adr/0034). Null when there is nothing to say. */
    fun syncStatus(state: com.cirava.app.data.circle.CircleSyncState, now: java.time.Instant, onRetry: () -> Unit): SyncStatusLine? = when (state) {
        com.cirava.app.data.circle.CircleSyncState.LocalOnly -> null
        com.cirava.app.data.circle.CircleSyncState.NeverSynced -> SyncStatusLine(res(R.string.circle_copy_sync_never), degraded = true, onRetry = onRetry)
        com.cirava.app.data.circle.CircleSyncState.Syncing -> SyncStatusLine(res(R.string.circle_copy_sync_syncing), degraded = false, onRetry = null)
        is com.cirava.app.data.circle.CircleSyncState.Synced -> SyncStatusLine(res(R.string.circle_copy_sync_synced, ago(java.time.Duration.between(state.at, now))), degraded = false, onRetry = onRetry)
        is com.cirava.app.data.circle.CircleSyncState.Offline -> SyncStatusLine(
            state.lastSyncedAt?.let { res(R.string.circle_copy_sync_offline_since, ago(java.time.Duration.between(it, now))) } ?: res(R.string.circle_copy_sync_offline_never),
            degraded = true, onRetry = onRetry
        )
    }

    private fun ago(d: java.time.Duration): UiText = when {
        d.seconds < 60 -> res(R.string.circle_copy_ago_just_now)
        d.toMinutes() < 60 -> plural(R.plurals.circle_copy_ago_minutes, d.toMinutes().toInt(), d.toMinutes())
        d.toHours() < 24 -> plural(R.plurals.circle_copy_ago_hours, d.toHours().toInt(), d.toHours())
        else -> plural(R.plurals.circle_copy_ago_days, d.toDays().toInt(), d.toDays())
    }


    fun role(role: Role): UiText = when (role) {
        Role.Owner -> res(R.string.circle_copy_role_owner)
        Role.Admin -> res(R.string.circle_copy_role_admin)
        Role.Member -> res(R.string.circle_copy_role_member)
    }

    fun membershipState(state: MembershipState): UiText = when (state) {
        MembershipState.Invited -> res(R.string.circle_copy_membership_invited)
        MembershipState.Pending -> res(R.string.circle_copy_membership_pending)
        MembershipState.Active -> res(R.string.circle_copy_membership_active)
        MembershipState.Suspended -> res(R.string.circle_copy_membership_suspended)
        MembershipState.Removed -> res(R.string.circle_copy_membership_removed)
        MembershipState.Left -> res(R.string.circle_copy_membership_left)
        MembershipState.Expired -> res(R.string.circle_copy_membership_expired)
    }

    /** [membershipState] inside a sentence, where English writes it in lower case. */
    private fun membershipStateInline(state: MembershipState): UiText = when (state) {
        MembershipState.Invited -> res(R.string.circle_copy_membership_invited_inline)
        MembershipState.Pending -> res(R.string.circle_copy_membership_pending_inline)
        MembershipState.Active -> res(R.string.circle_copy_membership_active_inline)
        MembershipState.Suspended -> res(R.string.circle_copy_membership_suspended_inline)
        MembershipState.Removed -> res(R.string.circle_copy_membership_removed_inline)
        MembershipState.Left -> res(R.string.circle_copy_membership_left_inline)
        MembershipState.Expired -> res(R.string.circle_copy_membership_expired_inline)
    }

    fun lifecycle(lifecycle: CircleLifecycle): UiText = when (lifecycle) {
        CircleLifecycle.Active -> res(R.string.circle_copy_lifecycle_active)
        CircleLifecycle.Expired -> res(R.string.circle_copy_lifecycle_expired)
        CircleLifecycle.Dissolved -> res(R.string.circle_copy_lifecycle_dissolved)
    }

    fun kind(kind: CircleKind, now: Instant): UiText = when (kind) {
        CircleKind.Permanent -> res(R.string.circle_copy_kind_permanent)
        is CircleKind.Temporary -> {
            val left = Duration.between(now, kind.expiresAt)
            if (left.isNegative || left.isZero) res(R.string.circle_copy_kind_ended) else res(R.string.circle_copy_kind_ends_in, duration(left))
        }
    }

    fun duration(d: Duration): UiText {
        val days = d.toDays()
        val hours = d.toHours() % 24
        val minutes = d.toMinutes() % 60
        return when {
            days > 0 -> res(R.string.circle_copy_duration_days_hours, days, hours)
            hours > 0 -> res(R.string.circle_copy_duration_hours_minutes, hours, minutes)
            else -> res(R.string.circle_copy_duration_minutes, maxOf(minutes, 1))
        }
    }

    /** Both directions, spelled out. Symmetry is shown, never assumed. */
    fun sharing(row: SharingRow): UiText {
        val mine = row.iShareWithThem
        val theirs = row.theyShareWithMe
        val toThem = if (mine == null) res(R.string.circle_copy_sharing_they_cant_see_yours)
            else mine.expiresAt?.let { res(R.string.circle_copy_sharing_you_share_until, until(it)) } ?: res(R.string.circle_copy_sharing_you_share)
        val toMe = if (theirs == null) res(R.string.circle_copy_sharing_you_cant_see_theirs)
            else theirs.expiresAt?.let { res(R.string.circle_copy_sharing_they_share_until, until(it)) } ?: res(R.string.circle_copy_sharing_they_share)
        return res(R.string.circle_copy_sharing_both, toThem, toMe)
    }

    // A raw instant ("2026-11-01T12:00:00Z") is a log line, not a time a person reads.
    private fun until(expiresAt: Instant): String =
        java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
            .withZone(java.time.ZoneId.systemDefault()).format(expiresAt)

    /** A time of day in the reader's zone and locale, for "driving since 14:05". */
    fun clock(at: Instant): String =
        java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).withZone(java.time.ZoneId.systemDefault()).format(at)

    fun action(action: Action): UiText = when (action) {
        Action.ViewCircle -> res(R.string.circle_copy_action_view_circle)
        Action.ViewMembers -> res(R.string.circle_copy_action_view_members)
        Action.UpdateCircle -> res(R.string.circle_copy_action_update_circle)
        Action.DissolveCircle -> res(R.string.circle_copy_action_dissolve_circle)
        Action.LeaveCircle -> res(R.string.circle_copy_action_leave_circle)
        Action.InviteMember -> res(R.string.circle_copy_action_invite_member)
        Action.RevokeInvitation -> res(R.string.circle_copy_action_revoke_invitation)
        Action.ConfirmMember -> res(R.string.circle_copy_action_confirm_member)
        Action.RemoveMember -> res(R.string.circle_copy_action_remove_member)
        Action.ChangeMemberRole -> res(R.string.circle_copy_action_change_member_role)
        Action.TransferOwnership -> res(R.string.circle_copy_action_transfer_ownership)
        Action.ViewLocation -> res(R.string.circle_copy_action_view_location)
        Action.StartSafetySession -> res(R.string.circle_copy_action_start_safety_session)
        Action.CompleteSafetySession -> res(R.string.circle_copy_action_complete_safety_session)
        Action.CancelSafetySession -> res(R.string.circle_copy_action_cancel_safety_session)
        Action.ViewSafety -> res(R.string.circle_copy_action_view_safety)
        Action.AcknowledgeSafetyAlert -> res(R.string.circle_copy_action_acknowledge_safety_alert)
        Action.ResolveSafetyAlert -> res(R.string.circle_copy_action_resolve_safety_alert)
        Action.ViewDriving -> res(R.string.circle_copy_action_view_driving)
        Action.ViewTrip -> res(R.string.circle_copy_action_view_trip)
        Action.ViewPlanner -> res(R.string.circle_copy_action_view_planner)
        Action.ViewGathering -> res(R.string.circle_copy_action_view_gathering)
        Action.CreateGathering -> res(R.string.circle_copy_action_create_gathering)
        Action.EditGathering -> res(R.string.circle_copy_action_edit_gathering)
        Action.CancelGathering -> res(R.string.circle_copy_action_cancel_gathering)
        Action.RespondToGathering -> res(R.string.circle_copy_action_respond_to_gathering)
        Action.ManageAttendees -> res(R.string.circle_copy_action_manage_attendees)
        Action.ViewGatheringArrival -> res(R.string.circle_copy_action_view_gathering_arrival)
        Action.ManageTask -> res(R.string.circle_copy_action_manage_task)
        Action.CompleteTask -> res(R.string.circle_copy_action_complete_task)
        Action.ManageShoppingList -> res(R.string.circle_copy_action_manage_shopping_list)
        Action.ViewAnnouncement -> res(R.string.circle_copy_action_view_announcement)
        Action.CreateAnnouncement -> res(R.string.circle_copy_action_create_announcement)
        Action.CreateAutomation -> res(R.string.circle_copy_action_create_automation)
        Action.ViewAutomation -> res(R.string.circle_copy_action_view_automation)
        Action.ViewAutomationExecution -> res(R.string.circle_copy_action_view_automation_execution)
        Action.EditOwnAutomation -> res(R.string.circle_copy_action_edit_own_automation)
        Action.DeleteOwnAutomation -> res(R.string.circle_copy_action_delete_own_automation)
        Action.ViewConversation -> res(R.string.circle_copy_action_view_conversation)
        Action.SendMessage -> res(R.string.circle_copy_action_send_message)
        Action.LeaveConversation -> res(R.string.circle_copy_action_leave_conversation)
        Action.EditOwnMessage -> res(R.string.circle_copy_action_edit_own_message)
        Action.DeleteOwnMessage -> res(R.string.circle_copy_action_delete_own_message)
        Action.ReactToMessage -> res(R.string.circle_copy_action_react_to_message)
        Action.StartDirectConversation -> res(R.string.circle_copy_action_start_direct_conversation)
    }

    fun decision(decision: Decision): UiText = when (decision) {
        is Decision.Allowed -> when (decision.basis) {
            Basis.ActiveMembership -> res(R.string.circle_copy_decision_active_membership)
            Basis.OwnerRole -> res(R.string.circle_copy_decision_owner_role)
            Basis.AdminRole -> res(R.string.circle_copy_decision_admin_role)
            Basis.Inviter -> res(R.string.circle_copy_decision_inviter)
            Basis.LocationGrant -> res(R.string.circle_copy_decision_location_grant)
            Basis.SafetySubject -> res(R.string.circle_copy_decision_safety_subject)
            Basis.SafetyAudience -> res(R.string.circle_copy_decision_safety_audience)
            Basis.DrivingGrant -> res(R.string.circle_copy_decision_driving_grant)
            Basis.TripGrant -> res(R.string.circle_copy_decision_trip_grant)
            Basis.GatheringHost -> res(R.string.circle_copy_decision_gathering_host)
            Basis.GatheringAttendee -> res(R.string.circle_copy_decision_gathering_attendee)
            Basis.GatheringGrant -> res(R.string.circle_copy_decision_gathering_grant)
            Basis.ConversationMember -> res(R.string.circle_copy_decision_conversation_member)
            Basis.Ownership -> res(R.string.circle_copy_decision_ownership)
        }
        is Decision.Denied -> res(R.string.circle_copy_decision_denied, denial(decision.reason))
    }

    fun denial(reason: DenialReason): UiText = when (reason) {
        DenialReason.NotAMember -> res(R.string.circle_copy_denial_not_amember)
        DenialReason.MembershipNotActive -> res(R.string.circle_copy_denial_membership_not_active)
        DenialReason.CircleNotActive -> res(R.string.circle_copy_denial_circle_not_active)
        DenialReason.InsufficientRole -> res(R.string.circle_copy_denial_insufficient_role)
        DenialReason.CannotActOnSelf -> res(R.string.circle_copy_denial_cannot_act_on_self)
        DenialReason.CannotActOnOwner -> res(R.string.circle_copy_denial_cannot_act_on_owner)
        DenialReason.OwnerMustTransferFirst -> res(R.string.circle_copy_denial_owner_must_transfer_first)
        DenialReason.TargetNotFound -> res(R.string.circle_copy_denial_target_not_found)
        DenialReason.TargetNotActiveMember -> res(R.string.circle_copy_denial_target_not_active_member)
        DenialReason.ResourceMismatch -> res(R.string.circle_copy_denial_resource_mismatch)
        DenialReason.NoLocationGrant -> res(R.string.circle_copy_denial_no_location_grant)
        DenialReason.LocationGrantExpired -> res(R.string.circle_copy_denial_location_grant_expired)
        DenialReason.LocationGrantRevoked -> res(R.string.circle_copy_denial_location_grant_revoked)
        DenialReason.NotTheGranter -> res(R.string.circle_copy_denial_not_the_granter)
        DenialReason.NotTheSubject -> res(R.string.circle_copy_denial_not_the_subject)
        DenialReason.NoDrivingGrant -> res(R.string.circle_copy_denial_no_driving_grant)
        DenialReason.DrivingGrantExpired -> res(R.string.circle_copy_denial_driving_grant_expired)
        DenialReason.DrivingGrantRevoked -> res(R.string.circle_copy_denial_driving_grant_revoked)
        DenialReason.NoTripGrant -> res(R.string.circle_copy_denial_no_trip_grant)
        DenialReason.TripGrantExpired -> res(R.string.circle_copy_denial_trip_grant_expired)
        DenialReason.TripGrantRevoked -> res(R.string.circle_copy_denial_trip_grant_revoked)
        DenialReason.NotTheHost -> res(R.string.circle_copy_denial_not_the_host)
        DenialReason.NotInvited -> res(R.string.circle_copy_denial_not_invited)
        DenialReason.GatheringCancelled -> res(R.string.circle_copy_denial_gathering_cancelled)
        DenialReason.NoGatheringGrant -> res(R.string.circle_copy_denial_no_gathering_grant)
        DenialReason.GatheringGrantExpired -> res(R.string.circle_copy_denial_gathering_grant_expired)
        DenialReason.GatheringGrantRevoked -> res(R.string.circle_copy_denial_gathering_grant_revoked)
        DenialReason.NotAConversationMember -> res(R.string.circle_copy_denial_not_aconversation_member)
        DenialReason.ConversationMembershipEnded -> res(R.string.circle_copy_denial_conversation_membership_ended)
        DenialReason.ConversationClosed -> res(R.string.circle_copy_denial_conversation_closed)
        DenialReason.NotTheSender -> res(R.string.circle_copy_denial_not_the_sender)
        // Not "you're not an admin": an admin cannot do this either. An automation is a sentence
        // somebody wrote about their own life (docs/adr/0046).
        DenialReason.NotTheOwner -> res(R.string.circle_copy_denial_not_the_owner)
    }

    fun error(error: CircleError): UiText = when (error) {
        CircleError.CircleNotFound -> res(R.string.circle_copy_error_circle_not_found)
        CircleError.MembershipNotFound -> res(R.string.circle_copy_error_membership_not_found)
        CircleError.GrantNotFound -> res(R.string.circle_copy_error_grant_not_found)
        is CircleError.Denied -> res(R.string.circle_copy_error_denied, denial(error.reason))
        is CircleError.InvalidMembershipTransition ->
            res(R.string.circle_copy_error_that_change_isn_t_possible, membershipStateInline(error.from))
        is CircleError.InvalidInvitationTransition -> res(R.string.circle_copy_error_invalid_invitation_transition)
        CircleError.Unavailable -> res(R.string.circle_copy_error_unavailable)
        is CircleError.InvitationRejected -> when (error.reason) {
            InvitationRejection.NotFound -> res(R.string.circle_copy_error_not_found)
            InvitationRejection.NotPending -> res(R.string.circle_copy_error_not_pending)
            InvitationRejection.Expired -> res(R.string.circle_copy_error_expired)
            InvitationRejection.Exhausted -> res(R.string.circle_copy_error_exhausted)
            InvitationRejection.WrongRecipient -> res(R.string.circle_copy_error_wrong_recipient)
            InvitationRejection.CircleNotActive -> res(R.string.circle_copy_error_circle_not_active)
            InvitationRejection.InviterCannotAccept -> res(R.string.circle_copy_error_inviter_cannot_accept)
            InvitationRejection.AlreadyMember -> res(R.string.circle_copy_error_already_member)
        }
        is CircleError.InvalidInput -> error.message.raw()
    }
}
