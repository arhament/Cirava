package com.cirava.app.domain.location.share

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.errorOrNull
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.hours

/**
 * The consent boundary over the real in-memory repositories. Every scenario the
 * threat model names: seeing without a grant, an owner assuming visibility, stale
 * visibility after removal or expiry, revocation by the wrong person, and the two
 * live answers — who can see me, who can I see.
 */
class LocationSharingServiceTest {

    private val start = Instant.parse("2026-09-16T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }

    private val repo = LocalCircleRepository()
    private val grants = LocalLocationShareRepository()
    private val authz = CircleAuthorization(repo, clock)
    private val circles = CircleService(repo, authz, clock)
    private val members = MembershipService(repo, authz, clock)
    private val invitations = InvitationService(repo, authz, clock)
    private val sharing = LocationSharingService(repo, grants, clock)

    private val owner = AccountId("acct_owner")
    private val sara = AccountId("acct_sara")
    private val ali = AccountId("acct_ali")

    private suspend fun family(): Circle = circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!

    private suspend fun join(circle: Circle, who: AccountId) {
        val inv = invitations.create(owner, circle.id, recipient = who).getOrNull()!!
        assertTrue(invitations.accept(who, inv.token).isOk)
    }

    private fun denied(outcome: CircleOutcome<*>, reason: DenialReason) =
        assertEquals(CircleError.Denied(reason), outcome.errorOrNull())

    // ---- granting ------------------------------------------------------------------

    @Test
    fun `membership alone grants nothing, in either direction`() = runTest {
        val c = family(); join(c, sara)
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), sharing.authorizeView(owner, sara, c.id))
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), sharing.authorizeView(sara, owner, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(sara).first())
        assertEquals(emptyList<Viewer>(), sharing.whoCanISee(owner).first())
    }

    @Test
    fun `a grant lets exactly the recipient see the granter, and nobody else`() = runTest {
        val c = family(); join(c, sara); join(c, ali)
        assertTrue(sharing.grant(sara, c.id, owner).isOk)

        assertEquals(Decision.Allowed(Basis.LocationGrant), sharing.authorizeView(owner, sara, c.id))
        // Direction matters: Sara did not receive anything.
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), sharing.authorizeView(sara, owner, c.id))
        // A third member is not covered.
        assertEquals(Decision.Denied(DenialReason.NoLocationGrant), sharing.authorizeView(ali, sara, c.id))
    }

    @Test
    fun `granting records an audit event naming granter and recipient, never a position`() = runTest {
        val c = family(); join(c, sara)
        sharing.grant(sara, c.id, owner, validFor = 2.hours)
        val event = repo.eventsFor(c.id).filterIsInstance<CircleEvent.LocationShareGranted>().single()
        assertEquals(sara, event.actor)
        assertEquals(owner, event.recipient)
        assertEquals(now.plusSeconds(7200), event.expiresAt)
    }

    @Test
    fun `granting is refused to non-members, inactive members, strangers and self`() = runTest {
        val c = family(); join(c, sara)
        denied(sharing.grant(ali, c.id, owner), DenialReason.NotAMember)
        denied(sharing.grant(sara, c.id, ali), DenialReason.TargetNotFound)
        assertTrue(sharing.grant(sara, c.id, sara).errorOrNull() is CircleError.InvalidInput)
        assertTrue(sharing.grant(sara, c.id, owner, validFor = 0.hours).errorOrNull() is CircleError.InvalidInput)
        assertTrue(members.remove(owner, c.id, sara).isOk)
        denied(sharing.grant(sara, c.id, owner), DenialReason.MembershipNotActive)
    }

    @Test
    fun `granting twice returns the same effective grant`() = runTest {
        val c = family(); join(c, sara)
        val first = sharing.grant(sara, c.id, owner).getOrNull()!!
        val second = sharing.grant(sara, c.id, owner).getOrNull()!!
        assertEquals(first.id, second.id)
    }

    // ---- losing visibility -----------------------------------------------------------

    @Test
    fun `revocation by the granter is immediate and final`() = runTest {
        val c = family(); join(c, sara)
        val g = sharing.grant(sara, c.id, owner).getOrNull()!!
        assertTrue(sharing.revoke(sara, g.id).isOk)
        assertEquals(Decision.Denied(DenialReason.LocationGrantRevoked), sharing.authorizeView(owner, sara, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(sara).first())
        assertTrue(repo.eventsFor(c.id).any { it is CircleEvent.LocationShareRevoked })
    }

    @Test
    fun `nobody but the granter can revoke — not the recipient, not the owner`() = runTest {
        val c = family(); join(c, sara); join(c, ali)
        val g = sharing.grant(sara, c.id, ali).getOrNull()!!
        denied(sharing.revoke(ali, g.id), DenialReason.NotTheGranter)
        denied(sharing.revoke(owner, g.id), DenialReason.NotTheGranter)
        assertEquals(Decision.Allowed(Basis.LocationGrant), sharing.authorizeView(ali, sara, c.id))
        assertEquals(CircleError.GrantNotFound, sharing.revoke(sara, GrantId("nope")).errorOrNull())
    }

    @Test
    fun `an expired grant stops working at the boundary with nothing having run`() = runTest {
        val c = family(); join(c, sara)
        sharing.grant(sara, c.id, owner, validFor = 2.hours)
        now = start.plusSeconds(7199)
        assertEquals(Decision.Allowed(Basis.LocationGrant), sharing.authorizeView(owner, sara, c.id))
        now = start.plusSeconds(7200)
        assertEquals(Decision.Denied(DenialReason.LocationGrantExpired), sharing.authorizeView(owner, sara, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(sara).first())
        // Granting again after expiry creates a fresh grant rather than reviving the old one.
        val fresh = sharing.grant(sara, c.id, owner).getOrNull()!!
        assertEquals(Decision.Allowed(Basis.LocationGrant), sharing.authorizeView(owner, sara, c.id))
        assertTrue(fresh.createdAt == now)
    }

    @Test
    fun `removing the viewer from the circle ends visibility without touching the grant`() = runTest {
        val c = family(); join(c, sara); join(c, ali)
        val g = sharing.grant(sara, c.id, ali).getOrNull()!!
        assertTrue(members.remove(owner, c.id, ali).isOk)
        assertEquals(Decision.Denied(DenialReason.MembershipNotActive), sharing.authorizeView(ali, sara, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(sara).first())
        assertEquals(GrantState.Granted, grants.getGrant(g.id)!!.state)
    }

    @Test
    fun `the granter leaving ends visibility too`() = runTest {
        val c = family(); join(c, sara)
        sharing.grant(sara, c.id, owner).getOrNull()!!
        assertTrue(members.leave(sara, c.id).isOk)
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), sharing.authorizeView(owner, sara, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanISee(owner).first())
    }

    @Test
    fun `dissolving the circle ends every grant inside it`() = runTest {
        val c = family(); join(c, sara)
        sharing.grant(sara, c.id, owner)
        assertTrue(circles.dissolve(owner, c.id).isOk)
        assertEquals(Decision.Denied(DenialReason.CircleNotActive), sharing.authorizeView(owner, sara, c.id))
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(sara).first())
        denied(sharing.grant(sara, c.id, owner), DenialReason.CircleNotActive)
    }

    // ---- the two live answers ----------------------------------------------------------

    @Test
    fun `who can see me and who can I see are exact mirrors and update live`() = runTest {
        val c = family(); join(c, sara); join(c, ali)
        sharing.grant(sara, c.id, owner)
        sharing.grant(sara, c.id, ali)
        sharing.grant(owner, c.id, sara)

        assertEquals(setOf(owner, ali), sharing.whoCanSeeMe(sara).first().map { it.account }.toSet())
        assertEquals(setOf(owner), sharing.whoCanISee(sara).first().map { it.account }.toSet())
        assertEquals(setOf(sara), sharing.whoCanSeeMe(owner).first().map { it.account }.toSet())
        assertEquals(emptyList<Viewer>(), sharing.whoCanSeeMe(ali).first())

        val g = grants.findGrant(c.id, sara, ali)!!
        sharing.revoke(sara, g.id)
        assertEquals(setOf(owner), sharing.whoCanSeeMe(sara).first().map { it.account }.toSet())
        assertFalse(sharing.whoCanISee(ali).first().any { it.account == sara })
    }

    @Test
    fun `a viewer entry says why and until when`() = runTest {
        val c = family(); join(c, sara)
        sharing.grant(sara, c.id, owner, validFor = 2.hours)
        val v = sharing.whoCanSeeMe(sara).first().single()
        assertEquals(owner, v.account)
        assertEquals(c.id, v.circleId)
        assertEquals(now.plusSeconds(7200), v.grant.expiresAt)
        assertEquals(LocationShareScope.Continuous, v.grant.scope)
    }
}
