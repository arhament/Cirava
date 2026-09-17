package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.driving.DrivingGrantId
import com.cirava.app.domain.driving.DrivingGrantState
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * `ViewDriving` is consent-gated exactly like `ViewLocation` (docs/adr/0025): the
 * target's grant for this circle, effective now, or nothing. Role is never read.
 */
class DrivingAuthorizationTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val circleId = CircleId("c1")
    private val owner = AccountId("acct_owner")
    private val admin = AccountId("acct_admin")
    private val member = AccountId("acct_member")
    private val target = AccountId("acct_target")
    private val stranger = AccountId("acct_stranger")
    private val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(3600))
    private val resource = Resource.MemberResource(circleId, target)

    private fun membership(account: AccountId, role: Role, state: MembershipState = MembershipState.Active) =
        Membership(circleId, account, role, state, now.minusSeconds(3600), now.minusSeconds(3600))

    private fun grant(circle: CircleId = circleId, granter: AccountId = target, expiresAt: Instant? = null, state: DrivingGrantState = DrivingGrantState.Granted) =
        DrivingShareGrant(DrivingGrantId("g"), granter, circle, now.minusSeconds(60), expiresAt, state, if (state == DrivingGrantState.Revoked) now.minusSeconds(1) else null)

    private fun decide(who: AccountId, mine: Membership?, theirs: Membership? = membership(target, Role.Member), grant: DrivingShareGrant? = null, circle: Circle = this.circle) =
        PermissionEvaluator.evaluate(who, Action.ViewDriving, resource, AuthorizationContext(circle, mine, theirs, now, drivingGrant = grant))

    @Test
    fun `with a grant, every active member sees it - owner, admin and member alike`() {
        listOf(owner to Role.Owner, admin to Role.Admin, member to Role.Member).forEach { (who, role) ->
            assertEquals("$who", Decision.Allowed(Basis.DrivingGrant), decide(who, membership(who, role), grant = grant()))
        }
    }

    @Test
    fun `without a grant, nobody sees it - owner and admin included`() {
        listOf(owner to Role.Owner, admin to Role.Admin, member to Role.Member).forEach { (who, role) ->
            assertEquals("$who", Decision.Denied(DenialReason.NoDrivingGrant), decide(who, membership(who, role)))
        }
    }

    @Test
    fun `an expired or revoked grant denies with its reason`() {
        assertEquals(Decision.Denied(DenialReason.DrivingGrantExpired), decide(member, membership(member, Role.Member), grant = grant(expiresAt = now)))
        assertEquals(Decision.Allowed(Basis.DrivingGrant), decide(member, membership(member, Role.Member), grant = grant(expiresAt = now.plusSeconds(1))))
        assertEquals(Decision.Denied(DenialReason.DrivingGrantRevoked), decide(member, membership(member, Role.Member), grant = grant(state = DrivingGrantState.Revoked)))
    }

    @Test
    fun `a grant for another circle or from another person is no grant`() {
        assertEquals(Decision.Denied(DenialReason.NoDrivingGrant), decide(member, membership(member, Role.Member), grant = grant(circle = CircleId("c-other"))))
        assertEquals(Decision.Denied(DenialReason.NoDrivingGrant), decide(member, membership(member, Role.Member), grant = grant(granter = owner)))
    }

    @Test
    fun `the subject cannot view themselves through this action, and a stranger is denied before any rule`() {
        assertEquals(Decision.Denied(DenialReason.CannotActOnSelf), decide(target, membership(target, Role.Member), grant = grant()))
        assertEquals(Decision.Denied(DenialReason.NotAMember), decide(stranger, null, grant = grant()))
    }

    @Test
    fun `a removed or expired viewer, a target who left, and an ended circle all deny`() {
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(member, membership(member, Role.Member, MembershipState.Removed), grant = grant()))
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(member, membership(member, Role.Member, MembershipState.Expired), grant = grant()))
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), decide(member, membership(member, Role.Member), theirs = membership(target, Role.Member, MembershipState.Left), grant = grant()))
        assertEquals(Decision.Denied(DenialReason.TargetNotFound), decide(member, membership(member, Role.Member), theirs = null, grant = grant()))
        val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), decide(owner, membership(owner, Role.Owner), grant = grant(), circle = dissolved))
        val expired = circle.copy(kind = CircleKind.Temporary(now.minusSeconds(1)))
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), decide(member, membership(member, Role.Member), grant = grant(), circle = expired))
    }

    @Test
    fun `a driving grant never unlocks location, and a location grant never unlocks driving`() {
        val ctx = AuthorizationContext(circle, membership(member, Role.Member), membership(target, Role.Member), now, drivingGrant = grant())
        assertEquals(Decision.Allowed(Basis.DrivingGrant), PermissionEvaluator.evaluate(member, Action.ViewDriving, resource, ctx))
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), PermissionEvaluator.evaluate(member, Action.ViewLocation, resource, ctx))
        val locationOnly = AuthorizationContext(
            circle, membership(member, Role.Member), membership(target, Role.Member), now,
            locationGrant = com.cirava.app.domain.location.share.LocationShareGrant(
                com.cirava.app.domain.location.share.GrantId("l"), target, member, circleId,
                com.cirava.app.domain.location.share.LocationShareScope.Continuous, now.minusSeconds(60), null,
                com.cirava.app.domain.location.share.GrantState.Granted
            )
        )
        assertEquals(Decision.Denied(DenialReason.NoDrivingGrant), PermissionEvaluator.evaluate(member, Action.ViewDriving, resource, locationOnly))
    }
}
