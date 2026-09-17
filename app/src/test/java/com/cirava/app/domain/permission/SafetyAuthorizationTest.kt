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

    private val ownRecord = listOf(Action.CompleteSafetySession, Action.CancelSafetySession, Action.ResolveSafetyAlert, Action.ViewSafety)

    @Test
    fun `a removed, expired, suspended, invited, pending or departed member sees and does nothing as audience`() {
        listOf(MembershipState.Removed, MembershipState.Expired, MembershipState.Suspended, MembershipState.Invited, MembershipState.Pending, MembershipState.Left).forEach { state ->
            allSafety.forEach { action ->
                assertEquals("$state $action", Decision.Denied(DenialReason.MembershipNotActive), decide(member, action, membership(member, Role.Admin, state)))
            }
        }
    }

    @Test
    fun `the subject keeps their own record whatever became of their membership - and nothing else`() {
        // Own-record actions are decided on one fact: the actor is the subject (ADR 0019 amendment).
        listOf(MembershipState.Removed, MembershipState.Expired, MembershipState.Suspended, MembershipState.Left).forEach { state ->
            ownRecord.forEach { action ->
                assertEquals("subject $state $action", Decision.Allowed(Basis.SafetySubject), decide(subject, action, membership(subject, Role.Member, state)))
            }
            // ...but cannot start a new one or ask for help without a live audience, and never acknowledges their own.
            assertEquals("$state start", Decision.Denied(DenialReason.MembershipNotActive), decide(subject, Action.StartSafetySession, membership(subject, Role.Member, state)))
            assertEquals("$state ack", Decision.Denied(DenialReason.MembershipNotActive), decide(subject, Action.AcknowledgeSafetyAlert, membership(subject, Role.Member, state)))
        }
        // No membership record at all (the circle forgot them entirely) changes nothing about ownership.
        ownRecord.forEach { action -> assertEquals("$action", Decision.Allowed(Basis.SafetySubject), decide(subject, action, null)) }
        assertEquals(Decision.Denied(DenialReason.NotAMember), decide(subject, Action.StartSafetySession, null))
    }

    @Test
    fun `a stranger is denied everything`() {
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.NotAMember), decide(stranger, action, null))
        }
    }

    @Test
    fun `an ended circle denies the audience everything and the subject everything but closing their own record`() {
        val expired = circle.copy(kind = CircleKind.Temporary(now.minusSeconds(1)))
        val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
        listOf(expired, dissolved).forEach { ended ->
            allSafety.forEach { action ->
                assertEquals("$action", Decision.Denied(DenialReason.CircleNotActive), decide(owner, action, membership(owner, Role.Owner), ended))
            }
            ownRecord.forEach { action ->
                assertEquals("subject $action", Decision.Allowed(Basis.SafetySubject), decide(subject, action, membership(subject, Role.Member), ended))
            }
            assertEquals(Decision.Denied(DenialReason.CircleNotActive), decide(subject, Action.StartSafetySession, membership(subject, Role.Member), ended))
        }
    }

    @Test
    fun `a safety resource from another circle, or a non-safety resource, is rejected before any rule`() {
        val other = Resource.SafetyResource(CircleId("c-other"), subject)
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.ResourceMismatch), decide(subject, action, membership(subject, Role.Member), res = Resource.CircleResource(circleId)))
        }
        // A different circle only matters where the circle is consulted: starting, and anything by the audience.
        listOf(Action.StartSafetySession, Action.AcknowledgeSafetyAlert).forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.ResourceMismatch), decide(subject, action, membership(subject, Role.Member), res = other))
        }
        allSafety.forEach { action ->
            assertEquals("$action", Decision.Denied(DenialReason.ResourceMismatch), decide(member, action, membership(member, Role.Member), res = other))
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
