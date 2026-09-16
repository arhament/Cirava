package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * The safety rules of the evaluator (docs/adr/0019): subject-gated, audience-gated,
 * role-blind. If an owner ever gains a say over someone else's check-in, or a removed
 * member keeps seeing an alert, one of these fails.
 */
class SafetyAuthorizationTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val circleId = CircleId("c1")
    private val owner = AccountId("acct_owner")
    private val admin = AccountId("acct_admin")
    private val member = AccountId("acct_member")
    private val subject = AccountId("acct_subject")
    private val stranger = AccountId("acct_stranger")
    private val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(3600))
    private val resource = Resource.SafetyResource(circleId, subject)

    private val subjectActions = listOf(Action.StartSafetySession, Action.CompleteSafetySession, Action.CancelSafetySession, Action.ResolveSafetyAlert)
    private val allSafety = subjectActions + Action.ViewSafety + Action.AcknowledgeSafetyAlert

    private fun membership(account: AccountId, role: Role, state: MembershipState = MembershipState.Active) =
        Membership(circleId, account, role, state, now.minusSeconds(3600), now.minusSeconds(3600))

    private fun decide(who: AccountId, action: Action, mine: Membership?, circle: Circle = this.circle, res: Resource = resource) =
        PermissionEvaluator.evaluate(who, action, res, AuthorizationContext(circle, mine, null, now))

    @Test
    fun `the subject may start, complete, cancel and resolve their own workflow - as a plain member`() {
        subjectActions.forEach { action ->
            assertEquals("$action", Decision.Allowed(Basis.SafetySubject), decide(subject, action, membership(subject, Role.Member)))
        }
        assertEquals(Decision.Allowed(Basis.SafetySubject), decide(subject, Action.ViewSafety, membership(subject, Role.Member)))
    }

    @Test
    fun `neither the owner nor an admin may act on someone else's workflow`() {
        listOf(owner to Role.Owner, admin to Role.Admin, member to Role.Member).forEach { (who, role) ->
            subjectActions.forEach { action ->
                assertEquals("$who $action", Decision.Denied(DenialReason.NotTheSubject), decide(who, action, membership(who, role)))
            }
        }
    }

    @Test
    fun `any active member of the audience circle may view and acknowledge, whatever their role`() {
        listOf(owner to Role.Owner, admin to Role.Admin, member to Role.Member).forEach { (who, role) ->
            assertEquals("$who view", Decision.Allowed(Basis.SafetyAudience), decide(who, Action.ViewSafety, membership(who, role)))
            assertEquals("$who ack", Decision.Allowed(Basis.SafetyAudience), decide(who, Action.AcknowledgeSafetyAlert, membership(who, role)))
        }
    }

    @Test
    fun `the subject cannot acknowledge their own alert`() {
        assertEquals(Decision.Denied(DenialReason.CannotActOnSelf), decide(subject, Action.AcknowledgeSafetyAlert, membership(subject, Role.Member)))
        assertEquals(Decision.Denied(DenialReason.CannotActOnSelf), decide(subject, Action.AcknowledgeSafetyAlert, membership(subject, Role.Owner)))
    }

    @Test
    fun `a removed, expired, suspended, invited or pending member sees and does nothing - even the subject`() {
        listOf(MembershipState.Removed, MembershipState.Expired, MembershipState.Suspended, MembershipState.Invited, MembershipState.Pending, MembershipState.Left).forEach { state ->
            allSafety.forEach { action ->
                assertEquals("$state $action", Decision.Denied(DenialReason.MembershipNotActive), decide(member, action, membership(member, Role.Admin, state)))
                assertEquals("subject $state $action", Decision.Denied(DenialReason.MembershipNotActive), decide(subject, action, membership(subject, Role.Member, state)))
            }
        }
    }

    @Test
    fun `a stranger is denied everything`() {
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.NotAMember), decide(stranger, action, null))
        }
    }

    @Test
    fun `an ended circle denies everything, including the subject confirming`() {
        val expired = circle.copy(kind = CircleKind.Temporary(now.minusSeconds(1)))
        val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.CircleNotActive), decide(subject, action, membership(subject, Role.Member), expired))
            assertEquals("$action", Decision.Denied(DenialReason.CircleNotActive), decide(owner, action, membership(owner, Role.Owner), dissolved))
        }
    }

    @Test
    fun `a safety resource from another circle, or a non-safety resource, is rejected before any rule`() {
        val other = Resource.SafetyResource(CircleId("c-other"), subject)
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.ResourceMismatch), decide(subject, action, membership(subject, Role.Member), res = other))
            assertEquals("$action", Decision.Denied(DenialReason.ResourceMismatch), decide(subject, action, membership(subject, Role.Member), res = Resource.CircleResource(circleId)))
        }
    }

    @Test
    fun `a location grant is never consulted on a safety path and safety never unlocks location`() {
        // Viewing an alert says nothing about viewing a position: that remains ViewLocation's grant-only rule.
        val ctx = AuthorizationContext(circle, membership(owner, Role.Owner), membership(subject, Role.Member), now)
        assertEquals(Decision.Allowed(Basis.SafetyAudience), PermissionEvaluator.evaluate(owner, Action.ViewSafety, resource, ctx))
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), PermissionEvaluator.evaluate(owner, Action.ViewLocation, Resource.MemberResource(circleId, subject), ctx))
    }
}
