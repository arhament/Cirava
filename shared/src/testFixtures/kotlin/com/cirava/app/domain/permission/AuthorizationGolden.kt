package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.driving.DrivingGrantId
import com.cirava.app.domain.driving.DrivingGrantState
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationMembershipState
import java.time.Instant

/**
 * The authorization contract as data (docs/adr/0031): one table of complete contexts
 * and the decision each must produce. The shared module runs it against the
 * evaluator; the backend runs the *same table* against contexts it builds from its
 * database rows, so the two sides can never drift apart silently. Every case names
 * the rule it pins; a change to a decision here is a deliberate product change.
 */
object AuthorizationGolden {

    data class Case(
        val name: String,
        val subject: AccountId,
        val action: Action,
        val resource: Resource,
        val context: AuthorizationContext,
        val expected: Decision
    )

    val now: Instant = Instant.parse("2026-09-18T12:00:00Z")
    val owner = AccountId("acct_owner")
    val admin = AccountId("acct_admin")
    val member = AccountId("acct_member")
    val other = AccountId("acct_other")
    val stranger = AccountId("acct_stranger")
    val circleId = CircleId("circle_family")
    val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(86_400))
    val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
    val expiredTemporary = Circle(CircleId("circle_trip"), "Trip", CircleKind.Temporary(now.minusSeconds(60)), owner, now.minusSeconds(3_600))

    fun membership(account: AccountId, role: Role = Role.Member, state: MembershipState = MembershipState.Active, circle: CircleId = circleId) =
        Membership(circle, account, role, state, now.minusSeconds(3_600), now.minusSeconds(3_600))

    private val ownerM = membership(owner, Role.Owner)
    private val adminM = membership(admin, Role.Admin)
    private val memberM = membership(member)
    private val otherM = membership(other)

    private fun ctx(
        subject: Membership?, target: Membership? = null, circle: Circle? = this.circle,
        locationGrant: LocationShareGrant? = null, drivingGrant: DrivingShareGrant? = null,
        tripGrant: com.cirava.app.domain.navigation.TripShareGrant? = null,
        gathering: com.cirava.app.domain.planner.Gathering? = null,
        attendee: com.cirava.app.domain.planner.Attendee? = null,
        gatheringGrant: com.cirava.app.domain.planner.GatheringShareGrant? = null,
        conversation: Conversation? = null, conversationMembership: ConversationMembership? = null
    ) = AuthorizationContext(
        circle = circle,
        subjectMembership = subject,
        targetMembership = target,
        now = now,
        locationGrant = locationGrant,
        drivingGrant = drivingGrant,
        tripGrant = tripGrant,
        gathering = gathering,
        attendee = attendee,
        gatheringGrant = gatheringGrant,
        conversation = conversation,
        conversationMembership = conversationMembership
    )

    private fun locationGrant(granter: AccountId, recipient: AccountId, state: GrantState = GrantState.Granted, expiresAt: Instant? = null, circle: CircleId = circleId) =
        LocationShareGrant(GrantId("g_${granter.value}_${recipient.value}"), granter, recipient, circle, LocationShareScope.Continuous, now.minusSeconds(600), expiresAt, state,
            revokedAt = if (state == GrantState.Revoked) now.minusSeconds(60) else null)

    private fun drivingGrant(granter: AccountId, state: DrivingGrantState = DrivingGrantState.Granted, expiresAt: Instant? = null, circle: CircleId = circleId) =
        DrivingShareGrant(DrivingGrantId("d_${granter.value}"), granter, circle, now.minusSeconds(600), expiresAt, state, revokedAt = if (state == DrivingGrantState.Revoked) now.minusSeconds(60) else null)

    private fun tripGrant(
        granter: AccountId,
        state: com.cirava.app.domain.navigation.TripGrantState = com.cirava.app.domain.navigation.TripGrantState.Granted,
        expiresAt: Instant? = null,
        circle: CircleId = circleId,
        trip: com.cirava.app.domain.navigation.TripId = tripId
    ) = com.cirava.app.domain.navigation.TripShareGrant(
        com.cirava.app.domain.navigation.TripGrantId("t_${granter.value}_${trip.value}"), granter, circle,
        trip, now.minusSeconds(600), expiresAt, state,
        revokedAt = if (state == com.cirava.app.domain.navigation.TripGrantState.Revoked) now.minusSeconds(60) else null
    )

    // ---- planner fixtures (docs/adr/0044) -----------------------------------------------------------
    private val gatheringId = com.cirava.app.domain.planner.GatheringId("gathering_1")

    private fun gathering(
        host: AccountId = member,
        visibility: com.cirava.app.domain.planner.GatheringVisibility = com.cirava.app.domain.planner.GatheringVisibility.Circle,
        cancelled: Boolean = false,
        id: com.cirava.app.domain.planner.GatheringId = gatheringId,
        circle: CircleId = circleId
    ) = com.cirava.app.domain.planner.Gathering(
        id = id, circleId = circle, host = host, title = "Dinner",
        window = com.cirava.app.domain.planner.TimeWindow(
            startsAt = now.plusSeconds(3_600), endsAt = now.plusSeconds(10_800),
            zone = java.time.ZoneOffset.UTC
        ),
        lifecycle = if (cancelled) com.cirava.app.domain.planner.GatheringLifecycle.Cancelled
        else com.cirava.app.domain.planner.GatheringLifecycle.Scheduled,
        visibility = visibility,
        createdAt = now.minusSeconds(600), updatedAt = now.minusSeconds(600),
        cancelledAt = if (cancelled) now.minusSeconds(60) else null
    )

    private fun invitation(
        account: AccountId,
        rsvp: com.cirava.app.domain.planner.Rsvp = com.cirava.app.domain.planner.Rsvp.Pending,
        gathering: com.cirava.app.domain.planner.GatheringId = gatheringId
    ) = com.cirava.app.domain.planner.Attendee(
        gatheringId = gathering, accountId = account, invitedAt = now.minusSeconds(300), rsvp = rsvp,
        respondedAt = if (rsvp == com.cirava.app.domain.planner.Rsvp.Pending) null else now.minusSeconds(120)
    )

    private fun gatheringGrant(
        granter: AccountId,
        state: com.cirava.app.domain.planner.GatheringGrantState = com.cirava.app.domain.planner.GatheringGrantState.Granted,
        expiresAt: Instant? = null,
        circle: CircleId = circleId,
        gathering: com.cirava.app.domain.planner.GatheringId = gatheringId
    ) = com.cirava.app.domain.planner.GatheringShareGrant(
        com.cirava.app.domain.planner.GatheringGrantId("gg_${granter.value}_${gathering.value}"), granter, circle,
        gathering, now.minusSeconds(600), expiresAt, state,
        revokedAt = if (state == com.cirava.app.domain.planner.GatheringGrantState.Revoked) now.minusSeconds(60) else null
    )

    private fun gatheringRes(host: AccountId = member, gathering: com.cirava.app.domain.planner.GatheringId = gatheringId) =
        Resource.GatheringResource(circleId, gathering, host)

    private fun arrivalRes(attendee: AccountId, gathering: com.cirava.app.domain.planner.GatheringId = gatheringId) =
        Resource.GatheringAttendeeResource(circleId, gathering, attendee)

    private fun taskRes(creator: AccountId = member) =
        Resource.TaskResource(circleId, com.cirava.app.domain.planner.TaskId("task_1"), creator)

    private val circleRes = Resource.CircleResource(circleId)
    private fun memberRes(target: AccountId) = Resource.MemberResource(circleId, target)
    private fun safetyRes(subject: AccountId) = Resource.SafetyResource(circleId, subject)
    private val tripId = com.cirava.app.domain.navigation.TripId("trip_1")
    private fun tripRes(traveller: AccountId, trip: com.cirava.app.domain.navigation.TripId = tripId) = Resource.TripResource(circleId, traveller, trip)
    private val invitationRes = Resource.InvitationResource(circleId, InvitationId("inv_1"), admin)

    private val direct = Conversation(ConversationId("conv_direct"), ConversationKind.Direct, null, member, now.minusSeconds(100))
    private val circleConv = Conversation(ConversationId("conv_circle"), ConversationKind.Circle, circleId, owner, now.minusSeconds(100))
    private fun convM(c: Conversation, account: AccountId, state: ConversationMembershipState = ConversationMembershipState.Active) =
        ConversationMembership(c.id, account, state, now.minusSeconds(90), if (state.isTerminal) now.minusSeconds(1) else null)

    /** One message in a conversation, named with the sender the rule itself checks (docs/adr/0045). */
    private fun msgRes(c: Conversation, sender: AccountId, id: String = "msg_1") =
        Resource.MessageResource(c.id, c.circleId, com.cirava.app.domain.messaging.MessageId(id), sender)

    private fun allowed(basis: Basis) = Decision.Allowed(basis)
    private fun denied(reason: DenialReason) = Decision.Denied(reason)

    val cases: List<Case> = listOf(
        // ---- circle gate --------------------------------------------------------------------------
        Case("member views circle", member, Action.ViewCircle, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("member views members", member, Action.ViewMembers, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("stranger has no membership", stranger, Action.ViewCircle, circleRes, ctx(null), denied(DenialReason.NotAMember)),
        Case("invited is not yet active", member, Action.ViewCircle, circleRes, ctx(membership(member, state = MembershipState.Invited)), denied(DenialReason.MembershipNotActive)),
        Case("pending is not yet active", member, Action.ViewCircle, circleRes, ctx(membership(member, state = MembershipState.Pending)), denied(DenialReason.MembershipNotActive)),
        Case("removed member is out", member, Action.ViewCircle, circleRes, ctx(membership(member, state = MembershipState.Removed)), denied(DenialReason.MembershipNotActive)),
        Case("left member is out", member, Action.ViewCircle, circleRes, ctx(membership(member, state = MembershipState.Left)), denied(DenialReason.MembershipNotActive)),
        Case("dissolved circle admits nobody", owner, Action.ViewCircle, circleRes, ctx(ownerM, circle = dissolved), denied(DenialReason.CircleNotActive)),
        Case("expired temporary circle admits nobody", owner, Action.ViewCircle, Resource.CircleResource(expiredTemporary.id), ctx(membership(owner, Role.Owner, circle = expiredTemporary.id), circle = expiredTemporary), denied(DenialReason.CircleNotActive)),
        Case("resource circle must match the context circle", member, Action.ViewCircle, Resource.CircleResource(CircleId("circle_other")), ctx(memberM), denied(DenialReason.ResourceMismatch)),
        Case("membership must be the subject's own", member, Action.ViewCircle, circleRes, ctx(otherM), denied(DenialReason.ResourceMismatch)),
        Case("no circle in context is a mismatch, never an answer", member, Action.ViewCircle, circleRes, ctx(memberM, circle = null), denied(DenialReason.ResourceMismatch)),

        // ---- roles --------------------------------------------------------------------------------
        Case("owner updates circle", owner, Action.UpdateCircle, circleRes, ctx(ownerM), allowed(Basis.OwnerRole)),
        Case("admin updates circle", admin, Action.UpdateCircle, circleRes, ctx(adminM), allowed(Basis.AdminRole)),
        Case("member cannot update circle", member, Action.UpdateCircle, circleRes, ctx(memberM), denied(DenialReason.InsufficientRole)),
        Case("only the owner dissolves", admin, Action.DissolveCircle, circleRes, ctx(adminM), denied(DenialReason.InsufficientRole)),
        Case("owner dissolves", owner, Action.DissolveCircle, circleRes, ctx(ownerM), allowed(Basis.OwnerRole)),
        Case("member leaves", member, Action.LeaveCircle, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("owner must transfer before leaving", owner, Action.LeaveCircle, circleRes, ctx(ownerM), denied(DenialReason.OwnerMustTransferFirst)),
        Case("admin invites", admin, Action.InviteMember, circleRes, ctx(adminM), allowed(Basis.AdminRole)),
        Case("member cannot invite", member, Action.InviteMember, circleRes, ctx(memberM), denied(DenialReason.InsufficientRole)),
        Case("inviter revokes own invitation", admin, Action.RevokeInvitation, invitationRes, ctx(adminM), allowed(Basis.Inviter)),
        Case("owner revokes any invitation", owner, Action.RevokeInvitation, invitationRes, ctx(ownerM), allowed(Basis.OwnerRole)),
        Case("member cannot revoke an invitation", member, Action.RevokeInvitation, invitationRes, ctx(memberM), denied(DenialReason.InsufficientRole)),
        Case("admin confirms a pending member", admin, Action.ConfirmMember, memberRes(other), ctx(adminM, membership(other, state = MembershipState.Pending)), allowed(Basis.AdminRole)),
        Case("admin removes a member", admin, Action.RemoveMember, memberRes(other), ctx(adminM, otherM), allowed(Basis.AdminRole)),
        Case("admin cannot remove the owner", admin, Action.RemoveMember, memberRes(owner), ctx(adminM, ownerM), denied(DenialReason.CannotActOnOwner)),
        Case("nobody removes themself", member, Action.RemoveMember, memberRes(member), ctx(memberM, memberM), denied(DenialReason.CannotActOnSelf)),
        Case("target must exist", admin, Action.RemoveMember, memberRes(stranger), ctx(adminM, null), denied(DenialReason.TargetNotFound)),
        Case("only the owner changes roles", admin, Action.ChangeMemberRole, memberRes(other), ctx(adminM, otherM), denied(DenialReason.InsufficientRole)),
        Case("owner changes a role", owner, Action.ChangeMemberRole, memberRes(other), ctx(ownerM, otherM), allowed(Basis.OwnerRole)),
        Case("owner transfers ownership to an active member", owner, Action.TransferOwnership, memberRes(other), ctx(ownerM, otherM), allowed(Basis.OwnerRole)),
        Case("ownership cannot go to a pending member", owner, Action.TransferOwnership, memberRes(other), ctx(ownerM, membership(other, state = MembershipState.Pending)), denied(DenialReason.TargetNotActiveMember)),
        Case("admin cannot transfer ownership", admin, Action.TransferOwnership, memberRes(other), ctx(adminM, otherM), denied(DenialReason.InsufficientRole)),

        // ---- location: consent, never role -------------------------------------------------------
        Case("recipient with a live grant views location", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member)), allowed(Basis.LocationGrant)),
        Case("owner without a grant cannot view location", owner, Action.ViewLocation, memberRes(other), ctx(ownerM, otherM), denied(DenialReason.NoLocationGrant)),
        Case("a grant to somebody else does not open location", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, admin)), denied(DenialReason.NoLocationGrant)),
        Case("expired location grant", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member, expiresAt = now.minusSeconds(1))), denied(DenialReason.LocationGrantExpired)),
        Case("revoked location grant", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member, state = GrantState.Revoked)), denied(DenialReason.LocationGrantRevoked)),
        Case("a grant from another circle does not carry over", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member, circle = CircleId("circle_other"))), denied(DenialReason.NoLocationGrant)),
        Case("nobody views their own location through a grant", member, Action.ViewLocation, memberRes(member), ctx(memberM, memberM), denied(DenialReason.CannotActOnSelf)),

        // ---- driving: consent, never role --------------------------------------------------------
        Case("circle member views driving under a grant", member, Action.ViewDriving, memberRes(other), ctx(memberM, otherM, drivingGrant = drivingGrant(other)), allowed(Basis.DrivingGrant)),
        Case("admin without a driving grant sees nothing", admin, Action.ViewDriving, memberRes(other), ctx(adminM, otherM), denied(DenialReason.NoDrivingGrant)),
        Case("revoked driving grant", member, Action.ViewDriving, memberRes(other), ctx(memberM, otherM, drivingGrant = drivingGrant(other, state = DrivingGrantState.Revoked)), denied(DenialReason.DrivingGrantRevoked)),
        Case("a location grant never unlocks driving", member, Action.ViewDriving, memberRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member)), denied(DenialReason.NoDrivingGrant)),

        // ---- trips: consent per trip, and nothing else carries over (docs/adr/0043) ----------------
        Case("circle member views a shared trip", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other)), allowed(Basis.TripGrant)),
        Case("owner without a trip grant sees no trip", owner, Action.ViewTrip, tripRes(other), ctx(ownerM, otherM), denied(DenialReason.NoTripGrant)),
        Case("admin role never unlocks a trip", admin, Action.ViewTrip, tripRes(other), ctx(adminM, otherM), denied(DenialReason.NoTripGrant)),
        Case("revoked trip grant", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other, state = com.cirava.app.domain.navigation.TripGrantState.Revoked)), denied(DenialReason.TripGrantRevoked)),
        Case("expired trip grant", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other, expiresAt = now.minusSeconds(1))), denied(DenialReason.TripGrantExpired)),
        Case("a trip grant from another circle does not carry over", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other, circle = CircleId("circle_other"))), denied(DenialReason.NoTripGrant)),
        Case("a grant for one trip does not unlock another", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other, trip = com.cirava.app.domain.navigation.TripId("trip_2"))), denied(DenialReason.NoTripGrant)),
        Case("a trip grant does not unlock a member resource", member, Action.ViewTrip, memberRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other)), denied(DenialReason.ResourceMismatch)),
        // ---- planner: the circle's plans are shared; changing them is not (docs/adr/0044) ---------
        Case("any active member sees the planner", member, Action.ViewPlanner, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("any active member posts an announcement", member, Action.CreateAnnouncement, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("any active member reads announcements", member, Action.ViewAnnouncement, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("any active member manages a shopping list", member, Action.ManageShoppingList, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("any active member creates a gathering", member, Action.CreateGathering, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("a removed member sees no planner", member, Action.ViewPlanner, circleRes, ctx(membership(member, state = MembershipState.Removed)), denied(DenialReason.MembershipNotActive)),

        Case("a circle gathering is visible to the circle", other, Action.ViewGathering, gatheringRes(), ctx(otherM, gathering = gathering()), allowed(Basis.ActiveMembership)),
        Case("an invite-only gathering is hidden from the uninvited", other, Action.ViewGathering, gatheringRes(), ctx(otherM, gathering = gathering(visibility = com.cirava.app.domain.planner.GatheringVisibility.InvitedOnly)), denied(DenialReason.NotInvited)),
        Case("an invite-only gathering is visible to its host", member, Action.ViewGathering, gatheringRes(), ctx(memberM, gathering = gathering(visibility = com.cirava.app.domain.planner.GatheringVisibility.InvitedOnly)), allowed(Basis.GatheringHost)),
        Case("an invite-only gathering is visible to an invitee", other, Action.ViewGathering, gatheringRes(), ctx(otherM, gathering = gathering(visibility = com.cirava.app.domain.planner.GatheringVisibility.InvitedOnly), attendee = invitation(other)), allowed(Basis.GatheringAttendee)),

        Case("the host edits their own gathering", member, Action.EditGathering, gatheringRes(), ctx(memberM, gathering = gathering()), allowed(Basis.GatheringHost)),
        Case("a member cannot edit someone else's gathering", other, Action.EditGathering, gatheringRes(), ctx(otherM, gathering = gathering()), denied(DenialReason.NotTheHost)),
        Case("an owner cannot rewrite someone else's gathering", owner, Action.EditGathering, gatheringRes(), ctx(ownerM, gathering = gathering()), denied(DenialReason.NotTheHost)),
        Case("an owner can call off a gathering in their circle", owner, Action.CancelGathering, gatheringRes(), ctx(ownerM, gathering = gathering()), allowed(Basis.OwnerRole)),
        Case("an admin can call off a gathering", admin, Action.CancelGathering, gatheringRes(), ctx(adminM, gathering = gathering()), allowed(Basis.AdminRole)),
        Case("a member cannot call off someone else's gathering", other, Action.CancelGathering, gatheringRes(), ctx(otherM, gathering = gathering()), denied(DenialReason.NotTheHost)),
        Case("a cancelled gathering cannot be edited", member, Action.EditGathering, gatheringRes(), ctx(memberM, gathering = gathering(cancelled = true)), denied(DenialReason.GatheringCancelled)),
        Case("a cancelled gathering cannot be cancelled again", member, Action.CancelGathering, gatheringRes(), ctx(memberM, gathering = gathering(cancelled = true)), denied(DenialReason.GatheringCancelled)),
        Case("the host manages the guest list", member, Action.ManageAttendees, gatheringRes(), ctx(memberM, gathering = gathering()), allowed(Basis.GatheringHost)),
        Case("a guest does not manage the guest list", other, Action.ManageAttendees, gatheringRes(), ctx(otherM, gathering = gathering(), attendee = invitation(other)), denied(DenialReason.NotTheHost)),
        Case("a gathering from another circle is a mismatch", member, Action.ViewGathering, gatheringRes(), ctx(memberM, gathering = gathering(circle = CircleId("circle_other"))), denied(DenialReason.ResourceMismatch)),

        Case("an invitee answers their own invitation", other, Action.RespondToGathering, gatheringRes(), ctx(otherM, gathering = gathering(), attendee = invitation(other)), allowed(Basis.GatheringAttendee)),
        Case("an uninvited member cannot RSVP", other, Action.RespondToGathering, gatheringRes(), ctx(otherM, gathering = gathering()), denied(DenialReason.NotInvited)),
        Case("nobody RSVPs on another person's behalf", member, Action.RespondToGathering, gatheringRes(), ctx(memberM, gathering = gathering(), attendee = invitation(other)), denied(DenialReason.NotInvited)),
        Case("a cancelled gathering takes no RSVP", other, Action.RespondToGathering, gatheringRes(), ctx(otherM, gathering = gathering(cancelled = true), attendee = invitation(other)), denied(DenialReason.GatheringCancelled)),

        Case("an attendee who shared is visible on their way", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other)), allowed(Basis.GatheringGrant)),
        Case("attending together does not reveal the journey", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM), denied(DenialReason.NoGatheringGrant)),
        Case("an owner sees no arrival without a grant", owner, Action.ViewGatheringArrival, arrivalRes(other), ctx(ownerM, otherM), denied(DenialReason.NoGatheringGrant)),
        Case("a revoked gathering grant", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other, state = com.cirava.app.domain.planner.GatheringGrantState.Revoked)), denied(DenialReason.GatheringGrantRevoked)),
        Case("an expired gathering grant", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other, expiresAt = now.minusSeconds(1))), denied(DenialReason.GatheringGrantExpired)),
        Case("a grant for one gathering does not unlock another", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other, gathering = com.cirava.app.domain.planner.GatheringId("gathering_2"))), denied(DenialReason.NoGatheringGrant)),
        Case("a gathering grant from another circle does not carry over", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other, circle = CircleId("circle_other"))), denied(DenialReason.NoGatheringGrant)),
        Case("a location grant never unlocks a gathering arrival", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member)), denied(DenialReason.NoGatheringGrant)),
        Case("a trip grant never unlocks a gathering arrival", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other)), denied(DenialReason.NoGatheringGrant)),
        Case("a gathering grant never unlocks location", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other)), denied(DenialReason.NoLocationGrant)),
        Case("a gathering grant never unlocks a trip", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, gatheringGrant = gatheringGrant(other)), denied(DenialReason.NoTripGrant)),
        Case("nobody watches themselves arrive", member, Action.ViewGatheringArrival, arrivalRes(member), ctx(memberM, memberM), denied(DenialReason.CannotActOnSelf)),
        Case("a left member's arrival is not visible", member, Action.ViewGatheringArrival, arrivalRes(other), ctx(memberM, otherM.copy(state = MembershipState.Left), gatheringGrant = gatheringGrant(other)), denied(DenialReason.TargetNotActiveMember)),

        Case("anyone in the circle ticks off a task", other, Action.CompleteTask, taskRes(), ctx(otherM), allowed(Basis.ActiveMembership)),
        Case("the creator edits their own task", member, Action.ManageTask, taskRes(member), ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("a member cannot edit someone else's task", other, Action.ManageTask, taskRes(member), ctx(otherM), denied(DenialReason.InsufficientRole)),
        Case("an owner manages any task in their circle", owner, Action.ManageTask, taskRes(member), ctx(ownerM), allowed(Basis.OwnerRole)),
        Case("an admin manages any task in their circle", admin, Action.ManageTask, taskRes(member), ctx(adminM), allowed(Basis.AdminRole)),

        Case("a location grant never unlocks a trip", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, locationGrant = locationGrant(other, member)), denied(DenialReason.NoTripGrant)),
        Case("a driving grant never unlocks a trip", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM, drivingGrant = drivingGrant(other)), denied(DenialReason.NoTripGrant)),
        Case("a trip grant never unlocks location", member, Action.ViewLocation, memberRes(other), ctx(memberM, otherM, tripGrant = tripGrant(other)), denied(DenialReason.NoLocationGrant)),
        Case("a left member's trip is not visible", member, Action.ViewTrip, tripRes(other), ctx(memberM, otherM.copy(state = MembershipState.Left), tripGrant = tripGrant(other)), denied(DenialReason.TargetNotActiveMember)),
        Case("nobody views their own trip through a grant", member, Action.ViewTrip, tripRes(member), ctx(memberM, memberM), denied(DenialReason.CannotActOnSelf)),

        // ---- safety: subject and audience ------------------------------------------------------------
        Case("subject starts a safety session", member, Action.StartSafetySession, safetyRes(member), ctx(memberM), allowed(Basis.SafetySubject)),
        Case("nobody starts a session for someone else", admin, Action.StartSafetySession, safetyRes(member), ctx(adminM), denied(DenialReason.NotTheSubject)),
        Case("subject completes own session even without a circle in context", member, Action.CompleteSafetySession, safetyRes(member), ctx(null, circle = null), allowed(Basis.SafetySubject)),
        // The same rule with a circle in hand, so the server can replay it from rows: the one above
        // deliberately has no circle and therefore cannot be expressed as a membership (docs/adr/0045).
        Case("subject completes own session inside a circle", member, Action.CompleteSafetySession, safetyRes(member), ctx(memberM), allowed(Basis.SafetySubject)),
        Case("subject cancels own session", member, Action.CancelSafetySession, safetyRes(member), ctx(memberM), allowed(Basis.SafetySubject)),
        Case("audience cannot cancel someone else's session", other, Action.CancelSafetySession, safetyRes(member), ctx(otherM), denied(DenialReason.NotTheSubject)),
        Case("audience views safety", other, Action.ViewSafety, safetyRes(member), ctx(otherM), allowed(Basis.SafetyAudience)),
        Case("audience acknowledges an alert", other, Action.AcknowledgeSafetyAlert, safetyRes(member), ctx(otherM), allowed(Basis.SafetyAudience)),
        Case("subject resolves own alert", member, Action.ResolveSafetyAlert, safetyRes(member), ctx(memberM), allowed(Basis.SafetySubject)),
        Case("audience cannot resolve someone else's alert", other, Action.ResolveSafetyAlert, safetyRes(member), ctx(otherM), denied(DenialReason.NotTheSubject)),
        Case("removed member is no audience", other, Action.ViewSafety, safetyRes(member), ctx(membership(other, state = MembershipState.Removed)), denied(DenialReason.MembershipNotActive)),

        // ---- conversations -------------------------------------------------------------------------------
        Case("direct participant views", member, Action.ViewConversation, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("direct participant sends", member, Action.SendMessage, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        // Editing and deleting are the sender's, and the *rule* now says so: the message names who
        // sent it, so an authorised caller that looked up the wrong message is refused rather than
        // trusted (docs/adr/0045).
        Case("the sender edits their own message", member, Action.EditOwnMessage, msgRes(direct, member), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("a participant cannot edit somebody else's message", member, Action.EditOwnMessage, msgRes(direct, other), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), denied(DenialReason.NotTheSender)),
        Case("the sender deletes their own message for everyone", member, Action.DeleteOwnMessage, msgRes(direct, member), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("a participant cannot delete somebody else's message for everyone", member, Action.DeleteOwnMessage, msgRes(direct, other), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), denied(DenialReason.NotTheSender)),
        // Reacting to somebody else's message is the point of a reaction, so ownership is not required.
        Case("a participant reacts to their own message", member, Action.ReactToMessage, msgRes(direct, member), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("a participant reacts to somebody else's message", member, Action.ReactToMessage, msgRes(direct, other), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("reacting in a closed conversation", member, Action.ReactToMessage, msgRes(direct, other), ctx(null, circle = null, conversation = direct.copy(lifecycle = ConversationLifecycle.Closed(now)), conversationMembership = convM(direct, member)), denied(DenialReason.ConversationClosed)),
        Case("a non-member cannot edit even their own message", other, Action.EditOwnMessage, msgRes(direct, other), ctx(null, circle = null, conversation = direct, conversationMembership = null), denied(DenialReason.NotAConversationMember)),
        Case("a message action on a conversation resource is a mismatch", member, Action.EditOwnMessage, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), denied(DenialReason.ResourceMismatch)),
        Case("a conversation action on a message resource is a mismatch", member, Action.ViewConversation, msgRes(direct, member), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member)), denied(DenialReason.ResourceMismatch)),
        Case("a circle action on a message resource is a mismatch", owner, Action.ViewCircle, msgRes(circleConv, owner), ctx(ownerM, conversation = circleConv, conversationMembership = convM(circleConv, owner)), denied(DenialReason.ResourceMismatch)),
        Case("editing in a circle conversation after removal from the circle", member, Action.EditOwnMessage, msgRes(circleConv, member), ctx(membership(member, state = MembershipState.Removed), conversation = circleConv, conversationMembership = convM(circleConv, member)), denied(DenialReason.MembershipNotActive)),
        Case("circle owner is not in a direct conversation", owner, Action.ViewConversation, Resource.ConversationResource(direct.id, null), ctx(ownerM, conversation = direct, conversationMembership = null), denied(DenialReason.NotAConversationMember)),
        Case("ended conversation membership", member, Action.ViewConversation, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct, conversationMembership = convM(direct, member, ConversationMembershipState.Removed)), denied(DenialReason.ConversationMembershipEnded)),
        Case("closed conversation can be left, not read", member, Action.ViewConversation, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct.copy(lifecycle = ConversationLifecycle.Closed(now)), conversationMembership = convM(direct, member)), denied(DenialReason.ConversationClosed)),
        Case("closed conversation leave", member, Action.LeaveConversation, Resource.ConversationResource(direct.id, null), ctx(null, circle = null, conversation = direct.copy(lifecycle = ConversationLifecycle.Closed(now)), conversationMembership = convM(direct, member)), allowed(Basis.ConversationMember)),
        Case("circle conversation needs a live circle membership too", member, Action.ViewConversation, Resource.ConversationResource(circleConv.id, circleId), ctx(memberM, conversation = circleConv, conversationMembership = convM(circleConv, member)), allowed(Basis.ConversationMember)),
        Case("circle conversation after removal from the circle", member, Action.ViewConversation, Resource.ConversationResource(circleConv.id, circleId), ctx(membership(member, state = MembershipState.Removed), conversation = circleConv, conversationMembership = convM(circleConv, member)), denied(DenialReason.MembershipNotActive)),
        Case("circle conversation of a dissolved circle", member, Action.ViewConversation, Resource.ConversationResource(circleConv.id, circleId), ctx(memberM, circle = dissolved, conversation = circleConv, conversationMembership = convM(circleConv, member)), denied(DenialReason.CircleNotActive)),
        Case("circle admin has no bypass into a conversation", admin, Action.ViewConversation, Resource.ConversationResource(circleConv.id, circleId), ctx(adminM, conversation = circleConv, conversationMembership = null), denied(DenialReason.NotAConversationMember)),
        Case("a circle action on a conversation resource is a mismatch", owner, Action.ViewCircle, Resource.ConversationResource(circleConv.id, circleId), ctx(ownerM, conversation = circleConv, conversationMembership = convM(circleConv, owner)), denied(DenialReason.ResourceMismatch)),
        Case("a conversation action on a circle resource is a mismatch", owner, Action.SendMessage, circleRes, ctx(ownerM), denied(DenialReason.ResourceMismatch)),
        Case("starting a direct conversation with an active co-member", member, Action.StartDirectConversation, memberRes(other), ctx(memberM, otherM), allowed(Basis.ActiveMembership)),
        Case("starting a direct conversation with an invited person", member, Action.StartDirectConversation, memberRes(other), ctx(memberM, membership(other, state = MembershipState.Invited)), denied(DenialReason.TargetNotActiveMember)),
        Case("starting a direct conversation with oneself", member, Action.StartDirectConversation, memberRes(member), ctx(memberM, memberM), denied(DenialReason.CannotActOnSelf)),

        // ---- automation (docs/adr/0046) ---------------------------------------------------------
        // Creating and viewing belong to the circle, exactly like a gathering. Editing and deleting
        // belong to the rule's owner and to nobody else — the circle's owner and an admin each get a
        // case of their own, precisely because "an owner can do anything" is the assumption this
        // design refuses: a rule is a sentence somebody wrote about their own life.
        Case("any active member creates an automation", member, Action.CreateAutomation, circleRes, ctx(memberM), allowed(Basis.ActiveMembership)),
        Case("any active member sees the circle's automations", other, Action.ViewAutomation, circleRes, ctx(otherM), allowed(Basis.ActiveMembership)),
        Case("any active member sees why one fired", other, Action.ViewAutomationExecution, circleRes, ctx(otherM), allowed(Basis.ActiveMembership)),
        Case("a removed member sees no automations", member, Action.ViewAutomation, circleRes, ctx(membership(member, state = MembershipState.Removed)), denied(DenialReason.MembershipNotActive)),
        Case("the author edits their own automation", member, Action.EditOwnAutomation, autoRes(member), ctx(memberM), allowed(Basis.Ownership)),
        Case("the author deletes their own automation", member, Action.DeleteOwnAutomation, autoRes(member), ctx(memberM), allowed(Basis.Ownership)),
        Case("a member cannot edit somebody else's automation", other, Action.EditOwnAutomation, autoRes(member), ctx(otherM), denied(DenialReason.NotTheOwner)),
        Case("the circle owner cannot rewrite somebody else's automation", owner, Action.EditOwnAutomation, autoRes(member), ctx(ownerM), denied(DenialReason.NotTheOwner)),
        Case("an admin cannot delete somebody else's automation", admin, Action.DeleteOwnAutomation, autoRes(member), ctx(adminM), denied(DenialReason.NotTheOwner)),
        Case("a personal automation is its owner's, with no circle at all", member, Action.EditOwnAutomation, autoRes(member, circle = null), ctx(null, circle = null), allowed(Basis.Ownership)),
        Case("a personal automation is nobody else's", other, Action.EditOwnAutomation, autoRes(member, circle = null), ctx(null, circle = null), denied(DenialReason.NotTheOwner)),
        Case("an automation action on a circle resource is a mismatch", member, Action.EditOwnAutomation, circleRes, ctx(memberM), denied(DenialReason.ResourceMismatch)),
        // The consequence of deciding ownership before the circle gate, pinned so it is a decision
        // rather than an accident: somebody removed from a circle can still delete the rule they
        // wrote in it. Whether it *runs* is settled at execution by the action's own permission.
        Case("a removed member can still delete the rule they wrote", member, Action.DeleteOwnAutomation, autoRes(member), ctx(membership(member, state = MembershipState.Removed)), allowed(Basis.Ownership)),
        Case("a removed member still cannot touch somebody else's rule", member, Action.DeleteOwnAutomation, autoRes(other), ctx(membership(member, state = MembershipState.Removed)), denied(DenialReason.NotTheOwner))
    )

    /** An automation rule owned by [by]; [circle] is null for a personal rule, which has none. */
    private fun autoRes(by: AccountId, circle: CircleId? = circleId) =
        Resource.AutomationResource(circle, com.cirava.app.domain.automation.AutomationId("auto_1"), by)

    /** A stable, order-preserving fingerprint of every decision; the backend asserts the same string. */
    fun fingerprint(decide: (Case) -> Decision = { PermissionEvaluator.evaluate(it.subject, it.action, it.resource, it.context) }): String =
        cases.joinToString("\n") { c -> "${c.name} => ${decide(c)}" }
}
