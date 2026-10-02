package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The rule table, denial-first. If a future change lets a role bypass a rule, one of
 * these fails.
 */
class PermissionEvaluatorTest {

    private val now = Instant.parse("2026-09-15T12:00:00Z")
    private val circleId = CircleId("c1")
    private val owner = AccountId("acct_owner")
    private val admin = AccountId("acct_admin")
    private val member = AccountId("acct_member")
    private val stranger = AccountId("acct_stranger")

    private val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(3600))

    private fun membership(account: AccountId, role: Role, state: MembershipState = MembershipState.Active) =
        Membership(circleId, account, role, state, now.minusSeconds(3600), now.minusSeconds(3600))

    private fun ctx(subject: Membership?, target: Membership? = null, circle: Circle = this.circle) =
        AuthorizationContext(circle, subject, target, now)

    private fun decide(
        subject: AccountId,
        action: Action,
        resource: Resource,
        subjectMembership: Membership?,
        target: Membership? = null,
        circle: Circle = this.circle
    ) = PermissionEvaluator.evaluate(subject, action, resource, ctx(subjectMembership, target, circle))

    private val circleRes = Resource.CircleResource(circleId)

    // ---- gates -------------------------------------------------------------------

    @Test
    fun `a non-member is denied every action`() {
        Action.entries.forEach { action ->
            val resource = resourceFor(action, member)
            val decision = decide(stranger, action, resource, subjectMembership = null, target = membership(member, Role.Member))
            assertEquals("$action", expectedGateDenial(action, DenialReason.NotAMember), decision)
        }
    }

    @Test
    fun `a removed member is denied every action - including viewing`() {
        val removed = membership(member, Role.Member, MembershipState.Removed)
        Action.entries.forEach { action ->
            val decision = decide(member, action, resourceFor(action, admin), removed, membership(admin, Role.Admin))
            assertEquals("$action", expectedGateDenial(action, DenialReason.MembershipNotActive), decision)
        }
    }

    @Test
    fun `pending, invited, suspended, left and expired members are all inactive`() {
        listOf(
            MembershipState.Invited, MembershipState.Pending, MembershipState.Suspended,
            MembershipState.Left, MembershipState.Expired
        ).forEach { state ->
            val decision = decide(member, Action.ViewCircle, circleRes, membership(member, Role.Member, state))
            assertEquals("$state", Decision.Denied(DenialReason.MembershipNotActive), decision)
        }
    }

    @Test
    fun `an expired temporary circle denies everything, even to its owner`() {
        val expiring = circle.copy(kind = CircleKind.Temporary(now.minusSeconds(1)))
        Action.entries.forEach { action ->
            val decision = decide(owner, action, resourceFor(action, member), membership(owner, Role.Owner), membership(member, Role.Member), expiring)
            assertEquals("$action", expectedGateDenial(action, DenialReason.CircleNotActive), decision)
        }
    }

    @Test
    fun `a dissolved circle denies everything`() {
        val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
        assertEquals(
            Decision.Denied(DenialReason.CircleNotActive),
            decide(owner, Action.ViewCircle, circleRes, membership(owner, Role.Owner), circle = dissolved)
        )
    }

    @Test
    fun `a resource from a different circle is rejected before any rule`() {
        val other = Resource.CircleResource(CircleId("c-other"))
        assertEquals(
            Decision.Denied(DenialReason.ResourceMismatch),
            decide(owner, Action.ViewCircle, other, membership(owner, Role.Owner))
        )
    }

    // ---- viewing ------------------------------------------------------------------

    @Test
    fun `every active member can view the circle and its members`() {
        listOf(Role.Owner, Role.Admin, Role.Member).forEach { role ->
            assertEquals(Decision.Allowed(Basis.ActiveMembership), decide(member, Action.ViewCircle, circleRes, membership(member, role)))
            assertEquals(Decision.Allowed(Basis.ActiveMembership), decide(member, Action.ViewMembers, circleRes, membership(member, role)))
        }
    }

    // ---- leaving ------------------------------------------------------------------

    @Test
    fun `members and admins can leave`() {
        assertTrue(decide(member, Action.LeaveCircle, circleRes, membership(member, Role.Member)).isAllowed)
        assertTrue(decide(admin, Action.LeaveCircle, circleRes, membership(admin, Role.Admin)).isAllowed)
    }

    @Test
    fun `the owner cannot leave without transferring first`() {
        assertEquals(
            Decision.Denied(DenialReason.OwnerMustTransferFirst),
            decide(owner, Action.LeaveCircle, circleRes, membership(owner, Role.Owner))
        )
    }

    // ---- management roles ---------------------------------------------------------

    @Test
    fun `update, invite and confirm are owner or admin only`() {
        listOf(Action.UpdateCircle, Action.InviteMember, Action.ConfirmMember).forEach { action ->
            assertEquals(Decision.Allowed(Basis.OwnerRole), decide(owner, action, circleRes, membership(owner, Role.Owner)))
            assertEquals(Decision.Allowed(Basis.AdminRole), decide(admin, action, circleRes, membership(admin, Role.Admin)))
            assertEquals(Decision.Denied(DenialReason.InsufficientRole), decide(member, action, circleRes, membership(member, Role.Member)))
        }
    }

    @Test
    fun `dissolve is owner only - admin cannot`() {
        assertEquals(Decision.Allowed(Basis.OwnerRole), decide(owner, Action.DissolveCircle, circleRes, membership(owner, Role.Owner)))
        assertEquals(Decision.Denied(DenialReason.InsufficientRole), decide(admin, Action.DissolveCircle, circleRes, membership(admin, Role.Admin)))
        assertEquals(Decision.Denied(DenialReason.InsufficientRole), decide(member, Action.DissolveCircle, circleRes, membership(member, Role.Member)))
    }

    // ---- removing -----------------------------------------------------------------

    @Test
    fun `nobody can remove the owner`() {
        val target = Resource.MemberResource(circleId, owner)
        val ownerMembership = membership(owner, Role.Owner)
        assertEquals(Decision.Denied(DenialReason.CannotActOnOwner), decide(admin, Action.RemoveMember, target, membership(admin, Role.Admin), ownerMembership))
        assertEquals(Decision.Denied(DenialReason.CannotActOnOwner), decide(member, Action.RemoveMember, target, membership(member, Role.Member), ownerMembership))
    }

    @Test
    fun `nobody removes themselves - that is leaving`() {
        assertEquals(
            Decision.Denied(DenialReason.CannotActOnSelf),
            decide(admin, Action.RemoveMember, Resource.MemberResource(circleId, admin), membership(admin, Role.Admin), membership(admin, Role.Admin))
        )
    }

    @Test
    fun `admin can remove a member but not another admin`() {
        assertEquals(
            Decision.Allowed(Basis.AdminRole),
            decide(admin, Action.RemoveMember, Resource.MemberResource(circleId, member), membership(admin, Role.Admin), membership(member, Role.Member))
        )
        val otherAdmin = AccountId("acct_admin2")
        assertEquals(
            Decision.Denied(DenialReason.InsufficientRole),
            decide(admin, Action.RemoveMember, Resource.MemberResource(circleId, otherAdmin), membership(admin, Role.Admin), membership(otherAdmin, Role.Admin))
        )
    }

    @Test
    fun `owner can remove admins and members`() {
        assertTrue(decide(owner, Action.RemoveMember, Resource.MemberResource(circleId, admin), membership(owner, Role.Owner), membership(admin, Role.Admin)).isAllowed)
        assertTrue(decide(owner, Action.RemoveMember, Resource.MemberResource(circleId, member), membership(owner, Role.Owner), membership(member, Role.Member)).isAllowed)
    }

    @Test
    fun `a member cannot remove anyone`() {
        assertEquals(
            Decision.Denied(DenialReason.InsufficientRole),
            decide(member, Action.RemoveMember, Resource.MemberResource(circleId, admin), membership(member, Role.Member), membership(admin, Role.Admin))
        )
    }

    @Test
    fun `removing an unknown target is TargetNotFound, not a crash`() {
        assertEquals(
            Decision.Denied(DenialReason.TargetNotFound),
            decide(owner, Action.RemoveMember, Resource.MemberResource(circleId, stranger), membership(owner, Role.Owner), target = null)
        )
    }

    // ---- roles and ownership -----------------------------------------------------

    @Test
    fun `a member cannot promote themselves or anyone else`() {
        assertEquals(
            Decision.Denied(DenialReason.CannotActOnSelf),
            decide(member, Action.ChangeMemberRole, Resource.MemberResource(circleId, member), membership(member, Role.Member), membership(member, Role.Member))
        )
        val other = AccountId("acct_other")
        assertEquals(
            Decision.Denied(DenialReason.InsufficientRole),
            decide(member, Action.ChangeMemberRole, Resource.MemberResource(circleId, other), membership(member, Role.Member), membership(other, Role.Member))
        )
    }

    @Test
    fun `an admin cannot change roles or transfer ownership`() {
        assertEquals(
            Decision.Denied(DenialReason.InsufficientRole),
            decide(admin, Action.ChangeMemberRole, Resource.MemberResource(circleId, member), membership(admin, Role.Admin), membership(member, Role.Member))
        )
        assertEquals(
            Decision.Denied(DenialReason.InsufficientRole),
            decide(admin, Action.TransferOwnership, Resource.MemberResource(circleId, member), membership(admin, Role.Admin), membership(member, Role.Member))
        )
    }

    @Test
    fun `owner cannot change the owner's role through ChangeMemberRole`() {
        assertEquals(
            Decision.Denied(DenialReason.CannotActOnSelf),
            decide(owner, Action.ChangeMemberRole, Resource.MemberResource(circleId, owner), membership(owner, Role.Owner), membership(owner, Role.Owner))
        )
    }

    @Test
    fun `owner can change an active member's role and transfer to an active member`() {
        assertEquals(
            Decision.Allowed(Basis.OwnerRole),
            decide(owner, Action.ChangeMemberRole, Resource.MemberResource(circleId, member), membership(owner, Role.Owner), membership(member, Role.Member))
        )
        assertEquals(
            Decision.Allowed(Basis.OwnerRole),
            decide(owner, Action.TransferOwnership, Resource.MemberResource(circleId, admin), membership(owner, Role.Owner), membership(admin, Role.Admin))
        )
    }

    @Test
    fun `ownership cannot be transferred to someone who is not active`() {
        listOf(MembershipState.Invited, MembershipState.Pending, MembershipState.Suspended).forEach { state ->
            assertEquals(
                "$state",
                Decision.Denied(DenialReason.TargetNotActiveMember),
                decide(owner, Action.TransferOwnership, Resource.MemberResource(circleId, member), membership(owner, Role.Owner), membership(member, Role.Member, state))
            )
        }
    }

    // ---- invitations ----------------------------------------------------------------

    @Test
    fun `an inviter can revoke their own invitation even as a plain member`() {
        // (A member cannot create one, but a demoted admin may still hold one.)
        val res = Resource.InvitationResource(circleId, InvitationId("inv1"), inviter = member)
        assertEquals(Decision.Allowed(Basis.Inviter), decide(member, Action.RevokeInvitation, res, membership(member, Role.Member)))
    }

    @Test
    fun `a member cannot revoke someone else's invitation, but owner and admin can`() {
        val res = Resource.InvitationResource(circleId, InvitationId("inv1"), inviter = admin)
        assertEquals(Decision.Denied(DenialReason.InsufficientRole), decide(member, Action.RevokeInvitation, res, membership(member, Role.Member)))
        assertEquals(Decision.Allowed(Basis.OwnerRole), decide(owner, Action.RevokeInvitation, res, membership(owner, Role.Owner)))
    }

    // ---- structural guarantees -------------------------------------------------------

    @Test
    fun `the only location action is consent-gated, never role-gated`() {
        // ViewLocation exists only because the grant model now does (ADR 0012). With no grant
        // in the context, every role — including owner — is denied. The full rule table lives
        // in ViewLocationEvaluationTest; this pins the structural guarantee.
        val res = Resource.MemberResource(circleId, member)
        listOf(owner to Role.Owner, admin to Role.Admin).forEach { (who, role) ->
            assertEquals(
                Decision.Denied(DenialReason.NoLocationGrant),
                decide(who, Action.ViewLocation, res, membership(who, role), membership(member, Role.Member))
            )
        }
        assertEquals(listOf(Action.ViewLocation), Action.entries.filter { it.name.contains("Location") })
    }

    @Test
    fun `evaluation is deterministic`() {
        val a = decide(admin, Action.RemoveMember, Resource.MemberResource(circleId, member), membership(admin, Role.Admin), membership(member, Role.Member))
        val b = decide(admin, Action.RemoveMember, Resource.MemberResource(circleId, member), membership(admin, Role.Admin), membership(member, Role.Member))
        assertEquals(a, b)
    }

    /**
     * What the gate sweeps should expect, action by action.
     *
     * The sweeps assert that a stranger, a removed member and an expired circle are denied *every*
     * action, with the gate's own reason. Two actions are decided **before** the gate and so give a
     * different reason: editing and deleting a rule answer from the resource's own owner, because a
     * personal rule has no circle for a gate to check (docs/adr/0046).
     *
     * They are still denied, and that is what the sweep is for; the reason is `NotTheOwner` because
     * in every sweep the rule belongs to somebody else. Spelled out here rather than excluded, so
     * "denied for a different reason" stays a decision somebody made instead of a hole.
     */
    private fun expectedGateDenial(action: Action, gateReason: DenialReason): Decision =
        if (action == Action.EditOwnAutomation || action == Action.DeleteOwnAutomation) {
            Decision.Denied(DenialReason.NotTheOwner)
        } else {
            Decision.Denied(gateReason)
        }

    private fun resourceFor(action: Action, target: AccountId): Resource = when (action) {
        Action.RemoveMember, Action.ChangeMemberRole, Action.TransferOwnership, Action.ViewLocation, Action.ViewDriving -> Resource.MemberResource(circleId, target)
        Action.RevokeInvitation -> Resource.InvitationResource(circleId, InvitationId("inv"), inviter = target)
        Action.StartSafetySession, Action.CompleteSafetySession, Action.CancelSafetySession,
        Action.ViewSafety, Action.AcknowledgeSafetyAlert, Action.ResolveSafetyAlert -> Resource.SafetyResource(circleId, target)
        // Editing or deleting a rule is decided from the resource's own owner, before the gate, so
        // the sweep has to hand it a rule rather than a circle — otherwise it asserts a
        // ResourceMismatch and proves nothing about membership. The rule belongs to [target], who in
        // every sweep is somebody other than the subject, so the gate's denial is still what is
        // being tested (docs/adr/0046).
        Action.EditOwnAutomation, Action.DeleteOwnAutomation ->
            Resource.AutomationResource(circleId, com.cirava.app.domain.automation.AutomationId("auto_sweep"), owner = target)
        else -> circleRes
    }
}
