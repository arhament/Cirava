package com.cirava.app.features.circles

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
data class SyncStatusLine(val text: String, val degraded: Boolean, val onRetry: (() -> Unit)?)

internal object CircleCopy {
    /** How the circle list stands relative to the server (docs/adr/0034). Null when there is nothing to say. */
    fun syncStatus(state: com.cirava.app.data.circle.CircleSyncState, now: java.time.Instant, onRetry: () -> Unit): SyncStatusLine? = when (state) {
        com.cirava.app.data.circle.CircleSyncState.LocalOnly -> null
        com.cirava.app.data.circle.CircleSyncState.NeverSynced -> SyncStatusLine("Not yet checked with Cirava — tap to try", degraded = true, onRetry = onRetry)
        com.cirava.app.data.circle.CircleSyncState.Syncing -> SyncStatusLine("Checking with Cirava…", degraded = false, onRetry = null)
        is com.cirava.app.data.circle.CircleSyncState.Synced -> SyncStatusLine("Up to date · checked ${ago(java.time.Duration.between(state.at, now))}", degraded = false, onRetry = onRetry)
        is com.cirava.app.data.circle.CircleSyncState.Offline -> SyncStatusLine(
            state.lastSyncedAt?.let { "Offline — showing what Cirava said ${ago(java.time.Duration.between(it, now))}. Tap to retry" } ?: "Offline — nothing from Cirava yet. Tap to retry",
            degraded = true, onRetry = onRetry
        )
    }

    private fun ago(d: java.time.Duration): String = when {
        d.seconds < 60 -> "just now"
        d.toMinutes() < 60 -> "${d.toMinutes()} min ago"
        d.toHours() < 24 -> "${d.toHours()} h ago"
        else -> "${d.toDays()} d ago"
    }


    fun role(role: Role): String = when (role) {
        Role.Owner -> "Owner"
        Role.Admin -> "Admin"
        Role.Member -> "Member"
    }

    fun membershipState(state: MembershipState): String = when (state) {
        MembershipState.Invited -> "Invited"
        MembershipState.Pending -> "Awaiting confirmation"
        MembershipState.Active -> "Active"
        MembershipState.Suspended -> "Suspended"
        MembershipState.Removed -> "Removed"
        MembershipState.Left -> "Left"
        MembershipState.Expired -> "Ended"
    }

    fun lifecycle(lifecycle: CircleLifecycle): String = when (lifecycle) {
        CircleLifecycle.Active -> "Active"
        CircleLifecycle.Expired -> "Ended"
        CircleLifecycle.Dissolved -> "Dissolved"
    }

    fun kind(kind: CircleKind, now: Instant): String = when (kind) {
        CircleKind.Permanent -> "Ongoing"
        is CircleKind.Temporary -> {
            val left = Duration.between(now, kind.expiresAt)
            if (left.isNegative || left.isZero) "Ended" else "Ends in ${duration(left)}"
        }
    }

    fun duration(d: Duration): String {
        val days = d.toDays()
        val hours = d.toHours() % 24
        val minutes = d.toMinutes() % 60
        return when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${minutes}m"
            else -> "${maxOf(minutes, 1)}m"
        }
    }

    /** Both directions, spelled out. Symmetry is shown, never assumed. */
    fun sharing(row: SharingRow): String {
        val mine = row.iShareWithThem
        val theirs = row.theyShareWithMe
        val toThem = if (mine == null) "they can't see your location" else "you're sharing your location with them" + until(mine.expiresAt)
        val toMe = if (theirs == null) "you can't see theirs" else "they're sharing theirs with you" + until(theirs.expiresAt)
        return "$toThem · $toMe"
    }

    // A raw instant ("2026-11-01T12:00:00Z") is a log line, not a time a person reads.
    private fun until(expiresAt: Instant?): String = if (expiresAt == null) "" else " until " +
        java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
            .withZone(java.time.ZoneId.systemDefault()).format(expiresAt)

    /** A time of day in the reader's zone and locale, for "driving since 14:05". */
    fun clock(at: Instant): String =
        java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).withZone(java.time.ZoneId.systemDefault()).format(at)

    fun action(action: Action): String = when (action) {
        Action.ViewCircle -> "See this circle"
        Action.ViewMembers -> "See who's in it"
        Action.UpdateCircle -> "Rename the circle"
        Action.DissolveCircle -> "Dissolve the circle"
        Action.LeaveCircle -> "Leave the circle"
        Action.InviteMember -> "Invite someone"
        Action.RevokeInvitation -> "Cancel an invitation"
        Action.ConfirmMember -> "Confirm someone who joined by link"
        Action.RemoveMember -> "Remove a member"
        Action.ChangeMemberRole -> "Change a member's role"
        Action.TransferOwnership -> "Hand over ownership"
        Action.ViewLocation -> "See someone's location"
        Action.StartSafetySession -> "Ask this circle to check on you"
        Action.CompleteSafetySession -> "Confirm you're okay"
        Action.CancelSafetySession -> "Cancel your check-in"
        Action.ViewSafety -> "See safety alerts here"
        Action.AcknowledgeSafetyAlert -> "Acknowledge someone's alert"
        Action.ResolveSafetyAlert -> "Resolve your own alert"
        Action.ViewDriving -> "See whether someone is driving"
        Action.ViewTrip -> "Follow someone's trip"
        Action.ViewPlanner -> "See this circle's plans"
        Action.ViewGathering -> "See this gathering"
        Action.CreateGathering -> "Plan a gathering"
        Action.EditGathering -> "Change this gathering"
        Action.CancelGathering -> "Call off this gathering"
        Action.RespondToGathering -> "Answer this invitation"
        Action.ManageAttendees -> "Change who's invited"
        Action.ViewGatheringArrival -> "See whether someone is on their way"
        Action.ManageTask -> "Change or remove a task"
        Action.CompleteTask -> "Tick off a task"
        Action.ManageShoppingList -> "Change a shopping list"
        Action.ViewAnnouncement -> "Read announcements"
        Action.CreateAnnouncement -> "Post an announcement"
        Action.CreateAutomation -> "Set up an automation"
        Action.ViewAutomation -> "See this circle's automations"
        Action.ViewAutomationExecution -> "See why an automation ran"
        Action.EditOwnAutomation -> "Change your own automation"
        Action.DeleteOwnAutomation -> "Delete your own automation"
        Action.ViewConversation -> "See this conversation"
        Action.SendMessage -> "Send a message here"
        Action.LeaveConversation -> "Leave this conversation"
        Action.EditOwnMessage -> "Edit your own message"
        Action.DeleteOwnMessage -> "Delete your own message"
        Action.ReactToMessage -> "React to a message"
        Action.StartDirectConversation -> "Message someone directly"
    }

    fun decision(decision: Decision): String = when (decision) {
        is Decision.Allowed -> when (decision.basis) {
            Basis.ActiveMembership -> "Yes — you're an active member"
            Basis.OwnerRole -> "Yes — you're the owner"
            Basis.AdminRole -> "Yes — you're an admin"
            Basis.Inviter -> "Yes — you sent it"
            Basis.LocationGrant -> "Yes — they chose to share it with you"
            Basis.SafetySubject -> "Yes — it's about you"
            Basis.SafetyAudience -> "Yes — they chose this circle"
            Basis.DrivingGrant -> "Yes — they chose to let this circle see it"
            Basis.TripGrant -> "Yes — they shared this trip with this circle"
            Basis.GatheringHost -> "Yes — you're hosting it"
            Basis.GatheringAttendee -> "Yes — you were invited"
            Basis.GatheringGrant -> "Yes — they shared this gathering with this circle"
            Basis.ConversationMember -> "Yes — you're in this conversation"
            Basis.Ownership -> "Yes — you wrote it"
        }
        is Decision.Denied -> "No — ${denial(decision.reason)}"
    }

    fun denial(reason: DenialReason): String = when (reason) {
        DenialReason.NotAMember -> "you're not in this circle"
        DenialReason.MembershipNotActive -> "your membership isn't active"
        DenialReason.CircleNotActive -> "this circle has ended"
        DenialReason.InsufficientRole -> "only the owner or an admin can do this"
        DenialReason.CannotActOnSelf -> "you can't do this to yourself"
        DenialReason.CannotActOnOwner -> "the owner can't be changed this way"
        DenialReason.OwnerMustTransferFirst -> "hand ownership to someone else first"
        DenialReason.TargetNotFound -> "that person isn't in this circle"
        DenialReason.TargetNotActiveMember -> "that person isn't an active member yet"
        DenialReason.ResourceMismatch -> "this belongs to a different circle"
        DenialReason.NoLocationGrant -> "they haven't chosen to share their location with you"
        DenialReason.LocationGrantExpired -> "their sharing with you has ended"
        DenialReason.LocationGrantRevoked -> "they stopped sharing with you"
        DenialReason.NotTheGranter -> "only the person sharing can stop it"
        DenialReason.NotTheSubject -> "only the person it's about can do this"
        DenialReason.NoDrivingGrant -> "they haven't chosen to share their driving state with this circle"
        DenialReason.DrivingGrantExpired -> "their driving sharing with this circle has ended"
        DenialReason.DrivingGrantRevoked -> "they stopped sharing their driving state"
        DenialReason.NoTripGrant -> "they haven't shared this trip with this circle"
        DenialReason.TripGrantExpired -> "their sharing of this trip has ended"
        DenialReason.TripGrantRevoked -> "they stopped sharing this trip"
        DenialReason.NotTheHost -> "only the person hosting it can do this"
        DenialReason.NotInvited -> "this was only shared with the people invited to it"
        DenialReason.GatheringCancelled -> "this gathering was called off"
        DenialReason.NoGatheringGrant -> "they haven't shared this gathering with this circle"
        DenialReason.GatheringGrantExpired -> "their sharing of this gathering has ended"
        DenialReason.GatheringGrantRevoked -> "they stopped sharing this gathering"
        DenialReason.NotAConversationMember -> "you're not in this conversation"
        DenialReason.ConversationMembershipEnded -> "you're no longer in this conversation"
        DenialReason.ConversationClosed -> "this conversation has ended"
        DenialReason.NotTheSender -> "only the person who sent it can do this"
        // Not "you're not an admin": an admin cannot do this either. An automation is a sentence
        // somebody wrote about their own life (docs/adr/0046).
        DenialReason.NotTheOwner -> "only the person who set it up can change it"
    }

    fun error(error: CircleError): String = when (error) {
        CircleError.CircleNotFound -> "That circle no longer exists."
        CircleError.MembershipNotFound -> "That person isn't in this circle."
        CircleError.GrantNotFound -> "That sharing no longer exists."
        is CircleError.Denied -> "You can't do that: ${denial(error.reason)}."
        is CircleError.InvalidMembershipTransition ->
            "That change isn't possible from ${membershipState(error.from).lowercase()}."
        is CircleError.InvalidInvitationTransition -> "That invitation can no longer be changed."
        CircleError.Unavailable -> "Couldn't reach Cirava. Nothing changed — try again when you're back online."
        is CircleError.InvitationRejected -> when (error.reason) {
            InvitationRejection.NotFound -> "That invitation doesn't exist."
            InvitationRejection.NotPending -> "That invitation has already been used or cancelled."
            InvitationRejection.Expired -> "That invitation has expired."
            InvitationRejection.Exhausted -> "That invitation has already been used."
            InvitationRejection.WrongRecipient -> "That invitation was for someone else."
            InvitationRejection.CircleNotActive -> "That circle has ended."
            InvitationRejection.InviterCannotAccept -> "You sent this invitation, so you can't accept it."
            InvitationRejection.AlreadyMember -> "You're already in this circle."
        }
        is CircleError.InvalidInput -> error.message
    }
}
