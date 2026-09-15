package com.cirava.app.domain.circle.service

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.circle.errorOrNull
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.Resource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * The services over the real local repository, with a controllable clock. These are
 * the scenarios the threat model names: stale access after removal, invitation replay
 * and theft, self-promotion, owner lock-in, temporary-becomes-permanent.
 */
class CircleServicesTest {

    private val start = Instant.parse("2026-09-15T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }

    private val repo = LocalCircleRepository()
    private val authz = CircleAuthorization(repo, clock)
    private val circles = CircleService(repo, authz, clock)
    private val members = MembershipService(repo, authz, clock)
    private val invitations = InvitationService(repo, authz, clock)

    private val owner = AccountId("acct_owner")
    private val alice = AccountId("acct_alice")
    private val bob = AccountId("acct_bob")

    private suspend fun family(): Circle = circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!

    /** Invite + accept as a targeted member, i.e. straight to Active. */
    private suspend fun join(circle: Circle, who: AccountId, by: AccountId = owner) {
        val inv = invitations.create(by, circle.id, recipient = who).getOrNull()!!
        assertTrue(invitations.accept(who, inv.token).isOk)
    }

    private suspend fun denied(outcome: CircleOutcome<*>, reason: DenialReason) {
        assertEquals(CircleError.Denied(reason), outcome.errorOrNull())
    }

    // ---- creation ----------------------------------------------------------------

    @Test
    fun `creating a circle makes the creator its single active owner and records the event`() = runTest {
        val circle = family()
        val membership = repo.getMembership(circle.id, owner)!!
        assertEquals(Role.Owner, membership.role)
        assertEquals(MembershipState.Active, membership.state)
        assertEquals(1, repo.getMemberships(circle.id).size)
        val event = repo.eventsFor(circle.id).single()
        assertTrue(event is CircleEvent.CircleCreated)
        assertEquals(owner, event.actor)
        assertEquals(start, event.at)
    }

    @Test
    fun `blank and oversized names are rejected before anything is stored`() = runTest {
        assertTrue(circles.create(owner, "   ", CircleKind.Permanent).errorOrNull() is CircleError.InvalidInput)
        assertTrue(circles.create(owner, "x".repeat(61), CircleKind.Permanent).errorOrNull() is CircleError.InvalidInput)
    }

    @Test
    fun `rename is owner or admin only and is recorded`() = runTest {
        val circle = family()
        join(circle, alice)
        denied(circles.rename(alice, circle.id, "Not mine"), DenialReason.InsufficientRole)
        assertEquals("Family", repo.getCircle(circle.id)!!.displayName)
        assertEquals("Home", circles.rename(owner, circle.id, "  Home  ").getOrNull()!!.displayName)
        assertTrue(circles.rename(owner, circle.id, " ").errorOrNull() is CircleError.InvalidInput)
        assertTrue(repo.eventsFor(circle.id).any { it is CircleEvent.CircleUpdated && it.actor == owner })
    }

    @Test
    fun `a temporary circle must end in the future`() = runTest {
        val outcome = circles.create(owner, "Past", CircleKind.Temporary(now.minusSeconds(1)))
        assertTrue(outcome.errorOrNull() is CircleError.InvalidInput)
    }

    // ---- invitations: security ----------------------------------------------------

    @Test
    fun `an invitation token is unguessable, unique and never printed`() = runTest {
        val circle = family()
        val a = invitations.create(owner, circle.id, recipient = null).getOrNull()!!
        val b = invitations.create(owner, circle.id, recipient = null).getOrNull()!!
        assertFalse(a.token == b.token)
        assertTrue(a.token.expose().length >= 43) // 32 bytes base64url, no padding
        assertFalse(a.toString().contains(a.token.expose()))
        assertTrue(a.toString().contains("InvitationToken(***)"))
    }

    @Test
    fun `a member cannot invite`() = runTest {
        val circle = family()
        join(circle, alice)
        denied(invitations.create(alice, circle.id, recipient = bob), DenialReason.InsufficientRole)
    }

    @Test
    fun `an expired invitation cannot be accepted and becomes Expired`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = alice, validFor = Duration.ofHours(1)).getOrNull()!!
        now = start.plus(Duration.ofHours(1))
        assertEquals(CircleError.InvitationRejected(InvitationRejection.Expired), invitations.accept(alice, inv.token).errorOrNull())
        assertEquals(InvitationState.Expired, repo.getInvitation(inv.id)!!.state)
        assertEquals(MembershipState.Invited, repo.getMembership(circle.id, alice)!!.state)
    }

    @Test
    fun `an invitation cannot be replayed - second use is rejected`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = null).getOrNull()!!
        assertTrue(invitations.accept(alice, inv.token).isOk)
        assertEquals(InvitationState.Accepted, repo.getInvitation(inv.id)!!.state)
        assertEquals(CircleError.InvitationRejected(InvitationRejection.NotPending), invitations.accept(bob, inv.token).errorOrNull())
        assertNull(repo.getMembership(circle.id, bob))
    }

    @Test
    fun `a stolen targeted invitation cannot be used by someone else`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = alice).getOrNull()!!
        assertEquals(CircleError.InvitationRejected(InvitationRejection.WrongRecipient), invitations.accept(bob, inv.token).errorOrNull())
        assertNull(repo.getMembership(circle.id, bob))
        assertEquals(InvitationState.Pending, repo.getInvitation(inv.id)!!.state)
    }

    @Test
    fun `a revoked invitation cannot be accepted and the Invited record is gone`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = alice).getOrNull()!!
        assertNotNull(repo.getMembership(circle.id, alice))
        assertTrue(invitations.revoke(owner, inv.id).isOk)
        assertNull(repo.getMembership(circle.id, alice))
        assertEquals(CircleError.InvitationRejected(InvitationRejection.NotPending), invitations.accept(alice, inv.token).errorOrNull())
    }

    @Test
    fun `the inviter cannot accept their own invitation`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = null).getOrNull()!!
        assertEquals(CircleError.InvitationRejected(InvitationRejection.InviterCannotAccept), invitations.accept(owner, inv.token).errorOrNull())
    }

    @Test
    fun `an unknown token is NotFound, not a crash`() = runTest {
        assertEquals(
            CircleError.InvitationRejected(InvitationRejection.NotFound),
            invitations.accept(alice, InvitationToken.fromExposed("not-a-real-token")).errorOrNull()
        )
    }

    @Test
    fun `accepting grants exactly Member and nothing more`() = runTest {
        val circle = family()
        join(circle, alice)
        val m = repo.getMembership(circle.id, alice)!!
        assertEquals(Role.Member, m.role)
        assertEquals(MembershipState.Active, m.state)
        denied(invitations.create(alice, circle.id, null), DenialReason.InsufficientRole)
        denied(circles.dissolve(alice, circle.id), DenialReason.InsufficientRole)
    }

    @Test
    fun `a link join is Pending until confirmed by someone who can invite`() = runTest {
        val circle = family()
        val link = invitations.create(owner, circle.id, recipient = null).getOrNull()!!
        assertTrue(invitations.accept(alice, link.token).isOk)
        assertEquals(MembershipState.Pending, repo.getMembership(circle.id, alice)!!.state)

        // Pending is not active: alice cannot view yet.
        denied(authz.authorize(alice, Action.ViewCircle, Resource.CircleResource(circle.id)), DenialReason.MembershipNotActive)

        assertTrue(members.confirm(owner, circle.id, alice).isOk)
        assertEquals(MembershipState.Active, repo.getMembership(circle.id, alice)!!.state)
        assertTrue(authz.authorize(alice, Action.ViewCircle, Resource.CircleResource(circle.id)).isOk)
    }

    @Test
    fun `declining a targeted invitation removes the Invited record`() = runTest {
        val circle = family()
        val inv = invitations.create(owner, circle.id, recipient = alice).getOrNull()!!
        assertTrue(invitations.decline(alice, inv.token).isOk)
        assertNull(repo.getMembership(circle.id, alice))
        assertEquals(InvitationState.Declined, repo.getInvitation(inv.id)!!.state)
    }

    // ---- membership: stale access and escalation ----------------------------------

    @Test
    fun `a removed member loses access on the very next evaluation`() = runTest {
        val circle = family()
        join(circle, alice)
        assertTrue(authz.authorize(alice, Action.ViewCircle, Resource.CircleResource(circle.id)).isOk)
        assertTrue(members.remove(owner, circle.id, alice).isOk)
        denied(authz.authorize(alice, Action.ViewCircle, Resource.CircleResource(circle.id)), DenialReason.MembershipNotActive)
        denied(members.leave(alice, circle.id), DenialReason.MembershipNotActive)
    }

    @Test
    fun `a member cannot promote themselves and cannot be made owner via changeRole`() = runTest {
        val circle = family()
        join(circle, alice)
        denied(members.changeRole(alice, circle.id, alice, Role.Admin), DenialReason.CannotActOnSelf)
        assertTrue(members.changeRole(owner, circle.id, alice, Role.Owner).errorOrNull() is CircleError.InvalidInput)
        assertEquals(Role.Member, repo.getMembership(circle.id, alice)!!.role)
    }

    @Test
    fun `admin cannot perform owner-only operations`() = runTest {
        val circle = family()
        join(circle, alice)
        join(circle, bob)
        assertTrue(members.changeRole(owner, circle.id, alice, Role.Admin).isOk)
        denied(circles.dissolve(alice, circle.id), DenialReason.InsufficientRole)
        denied(members.transferOwnership(alice, circle.id, bob), DenialReason.InsufficientRole)
        denied(members.changeRole(alice, circle.id, bob, Role.Admin), DenialReason.InsufficientRole)
    }

    @Test
    fun `the owner cannot leave until ownership is transferred`() = runTest {
        val circle = family()
        join(circle, alice)
        denied(members.leave(owner, circle.id), DenialReason.OwnerMustTransferFirst)
        assertTrue(members.transferOwnership(owner, circle.id, alice).isOk)
        assertTrue(members.leave(owner, circle.id).isOk)
    }

    @Test
    fun `ownership transfer flips both roles so there is always exactly one owner`() = runTest {
        val circle = family()
        join(circle, alice)
        assertTrue(members.transferOwnership(owner, circle.id, alice).isOk)
        val all = repo.getMemberships(circle.id)
        assertEquals(1, all.count { it.role == Role.Owner })
        assertEquals(Role.Owner, repo.getMembership(circle.id, alice)!!.role)
        assertEquals(Role.Admin, repo.getMembership(circle.id, owner)!!.role)
        // The old owner is now an admin and cannot take it back unilaterally.
        denied(members.transferOwnership(owner, circle.id, owner), DenialReason.CannotActOnSelf)
        denied(members.transferOwnership(owner, circle.id, alice), DenialReason.InsufficientRole)
    }

    @Test
    fun `every sensitive change appends an event naming actor and time`() = runTest {
        val circle = family()
        now = start.plusSeconds(10)
        val inv = invitations.create(owner, circle.id, recipient = alice).getOrNull()!!
        now = start.plusSeconds(20)
        invitations.accept(alice, inv.token)
        now = start.plusSeconds(30)
        members.changeRole(owner, circle.id, alice, Role.Admin)
        now = start.plusSeconds(40)
        members.remove(owner, circle.id, alice)

        val events = repo.eventsFor(circle.id)
        assertEquals(
            listOf(
                CircleEvent.CircleCreated::class, CircleEvent.InvitationCreated::class,
                CircleEvent.InvitationAccepted::class, CircleEvent.MemberRoleChanged::class,
                CircleEvent.MemberRemoved::class
            ),
            events.map { it::class }
        )
        assertEquals(listOf(0L, 10L, 20L, 30L, 40L), events.map { it.at.epochSecond - start.epochSecond })
        assertTrue(events.none { it.toString().contains(inv.token.expose()) })
    }

    // ---- temporary circles ------------------------------------------------------------

    @Test
    fun `a temporary circle cannot remain active after expiry - even to its owner`() = runTest {
        val circle = circles.create(owner, "Wedding", CircleKind.Temporary(start.plus(Duration.ofHours(6)))).getOrNull()!!
        join(circle, alice)
        assertTrue(authz.authorize(alice, Action.ViewCircle, Resource.CircleResource(circle.id)).isOk)

        now = start.plus(Duration.ofHours(6))
        denied(authz.authorize(owner, Action.ViewCircle, Resource.CircleResource(circle.id)), DenialReason.CircleNotActive)
        denied(invitations.create(owner, circle.id, recipient = bob), DenialReason.CircleNotActive)
    }

    @Test
    fun `reconciling expiry persists Expired for the circle and all non-terminal memberships`() = runTest {
        val circle = circles.create(owner, "Trip", CircleKind.Temporary(start.plus(Duration.ofDays(1)))).getOrNull()!!
        join(circle, alice)
        val pendingInvite = invitations.create(owner, circle.id, recipient = bob).getOrNull()!!
        assertNotNull(pendingInvite)

        now = start.plus(Duration.ofDays(1))
        val reconciled = circles.reconcileExpiry(circle.id).getOrNull()!!
        assertEquals(CircleLifecycle.Expired, reconciled.lifecycle)
        repo.getMemberships(circle.id).forEach { assertEquals("${it.accountId}", MembershipState.Expired, it.state) }
        assertTrue(repo.eventsFor(circle.id).any { it is CircleEvent.CircleExpired })
        assertEquals(2, repo.eventsFor(circle.id).count { it is CircleEvent.MembershipExpired && it.member in setOf(owner, alice) })
    }

    @Test
    fun `reconcile is a no-op on an active circle`() = runTest {
        val circle = family()
        assertEquals(circle, circles.reconcileExpiry(circle.id).getOrNull())
        assertEquals(1, repo.eventsFor(circle.id).size)
    }

    @Test
    fun `dissolving ends every membership and denies everything after`() = runTest {
        val circle = family()
        join(circle, alice)
        assertTrue(circles.dissolve(owner, circle.id).isOk)
        assertEquals(CircleLifecycle.Dissolved, repo.getCircle(circle.id)!!.lifecycle)
        repo.getMemberships(circle.id).forEach { assertEquals(MembershipState.Expired, it.state) }
        denied(authz.authorize(owner, Action.ViewCircle, Resource.CircleResource(circle.id)), DenialReason.CircleNotActive)
    }

    @Test
    fun `the overview only lists circles where the account has a non-terminal membership`() = runTest {
        val a = family()
        val b = circles.create(owner, "Trip", CircleKind.Permanent).getOrNull()!!
        join(a, alice)
        join(b, alice)
        members.remove(owner, b.id, alice)

        val visible = repo.observeCirclesFor(alice).first()
        assertEquals(listOf(a.id), visible.map { it.id })
    }
}
