package com.cirava.app.domain.permission

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * The nine conditions for seeing someone's location, each proven necessary by
 * removing it. Denial first; the single allowed case is last.
 */
class ViewLocationEvaluationTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val circleId = CircleId("c1")
    private val otherCircle = CircleId("c2")
    private val owner = AccountId("acct_owner")
    private val admin = AccountId("acct_admin")
    private val sara = AccountId("acct_sara")
    private val viewer = AccountId("acct_viewer")

    private val circle = Circle(circleId, "Family", CircleKind.Permanent, owner, now.minusSeconds(3600))

    private fun member(account: AccountId, role: Role = Role.Member, state: MembershipState = MembershipState.Active, circle: CircleId = circleId) =
        Membership(circle, account, role, state, now.minusSeconds(3600), now.minusSeconds(3600))

    private fun grant(
        granter: AccountId = sara,
        recipient: AccountId = viewer,
        circle: CircleId = circleId,
        state: GrantState = GrantState.Granted,
        expiresAt: Instant? = null,
        revokedAt: Instant? = null
    ) = LocationShareGrant(GrantId("g1"), granter, recipient, circle, LocationShareScope.Continuous, now.minusSeconds(600), expiresAt, state, revokedAt)

    private fun decide(
        subject: AccountId,
        subjectMembership: Membership?,
        target: Membership? = member(sara),
        grant: LocationShareGrant? = grant(),
        circle: Circle = this.circle,
        resource: Resource = Resource.MemberResource(circleId, sara)
    ) = PermissionEvaluator.evaluate(
        subject, Action.ViewLocation, resource,
        AuthorizationContext(circle, subjectMembership, target, now, grant)
    )

    @Test
    fun `no grant means no location, for every role`() {
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(viewer, member(viewer), grant = null))
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(owner, member(owner, Role.Owner), grant = null))
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(admin, member(admin, Role.Admin), grant = null))
    }

    @Test
    fun `the owner with someone else's grant is still denied`() {
        // Sara shared with the viewer; the owner is not the recipient. Ownership buys nothing.
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(owner, member(owner, Role.Owner), grant = grant(recipient = viewer)))
    }

    @Test
    fun `a grant from the wrong person is no grant`() {
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(viewer, member(viewer), grant = grant(granter = admin)))
    }

    @Test
    fun `a grant for the wrong circle is no grant`() {
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), decide(viewer, member(viewer), grant = grant(circle = otherCircle)))
    }

    @Test
    fun `an expired grant is denied as expired`() {
        assertEquals(Decision.Denied(DenialReason.LocationGrantExpired), decide(viewer, member(viewer), grant = grant(expiresAt = now)))
        assertEquals(Decision.Denied(DenialReason.LocationGrantExpired), decide(viewer, member(viewer), grant = grant(state = GrantState.Expired)))
    }

    @Test
    fun `a revoked grant is denied as revoked`() {
        assertEquals(Decision.Denied(DenialReason.LocationGrantRevoked), decide(viewer, member(viewer), grant = grant(state = GrantState.Revoked, revokedAt = now.minusSeconds(1))))
    }

    @Test
    fun `a removed viewer fails at the gate, before the grant is even read`() {
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), decide(viewer, member(viewer, state = MembershipState.Removed)))
        assertEquals(Decision.Denied(DenialReason.NotAMember), decide(viewer, subjectMembership = null))
    }

    @Test
    fun `a target who left or was removed cannot be seen, grant or not`() {
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), decide(viewer, member(viewer), target = member(sara, state = MembershipState.Left)))
        assertEquals(Decision.Denied(DenialReason.TargetNotFound), decide(viewer, member(viewer), target = null))
    }

    @Test
    fun `an inactive circle denies everyone`() {
        val dissolved = circle.copy(lifecycle = CircleLifecycle.Dissolved)
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), decide(viewer, member(viewer), circle = dissolved))
    }

    @Test
    fun `you cannot view yourself through a circle`() {
        assertEquals(Decision.Denied(DenialReason.CannotActOnSelf), decide(sara, member(sara), resource = Resource.MemberResource(circleId, sara)))
    }

    @Test
    fun `a circle resource is the wrong shape`() {
        assertEquals(Decision.Denied(DenialReason.ResourceMismatch), decide(viewer, member(viewer), resource = Resource.CircleResource(circleId)))
    }

    @Test
    fun `the one allowed case, and its basis is the grant, not a role`() {
        assertEquals(Decision.Allowed(Basis.LocationGrant), decide(viewer, member(viewer)))
        // A plain member, not an owner, with a still-valid bounded grant.
        assertEquals(Decision.Allowed(Basis.LocationGrant), decide(viewer, member(viewer), grant = grant(expiresAt = now.plusSeconds(1))))
    }
}
