package com.cirava.backend.circles

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CircleView
import com.cirava.contract.v1.CirclesSnapshot
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Circles shared between accounts through the server: two (and three) real
 * sessions driving the contract, with every decision made by the shared evaluator
 * over rows. Deterministic: the clock is ours and every step asserts the server's
 * answer before the next.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CircleFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent(key: String = UUID.randomUUID().toString()) = header("Idempotency-Key", key)

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null, key: String = UUID.randomUUID().toString()): HttpResponse =
        post(path) {
            auth(grant); idempotent(key); contentType(ContentType.Application.Json)
            setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
        }

    private suspend fun HttpResponse.view(): CircleView {
        assertTrue(status.value in 200..299, bodyAsText())
        return parse(CircleMutationResponse.serializer()).view
    }

    private suspend fun HttpClient.snapshot(grant: SessionGrant): CirclesSnapshot = get("/v1/circles") { auth(grant) }.parse(CirclesSnapshot.serializer())

    private suspend fun HttpClient.create(grant: SessionGrant, name: String = "Family", key: String = UUID.randomUUID().toString()): CircleView =
        mutate("/v1/circles", grant, CreateCircleRequest.serializer(), CreateCircleRequest(name, "Permanent"), key).view()

    private suspend fun HttpClient.invite(grant: SessionGrant, circleId: String, recipient: String? = null): CreateInvitationResponse {
        val r = mutate("/v1/circles/$circleId/invitations", grant, CreateInvitationRequest.serializer(), CreateInvitationRequest(recipient))
        assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        return r.parse(CreateInvitationResponse.serializer())
    }

    private suspend fun HttpClient.accept(grant: SessionGrant, token: String): HttpResponse =
        mutate("/v1/invitations/accept", grant, InvitationTokenRequest.serializer(), InvitationTokenRequest(token))

    private suspend fun signIn(client: HttpClient, name: String) = IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-test-$name-1", name)).session

    @Test
    fun `a circle is created with its owner, once per idempotency key, and only its members see it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val key = UUID.randomUUID().toString()
        val created = client.create(ana, "Family", key)
        assertEquals("Family", created.circle.displayName)
        assertEquals("Active", created.circle.lifecycle)
        assertEquals(ana.accountId, created.circle.createdBy)
        assertEquals(listOf("Owner" to "Active"), created.memberships.map { it.role to it.state })
        assertEquals(ana.accountId, created.memberships.single().accountId)
        assertEquals(clock.instant(), created.memberships.single().since, "joinedAt is the server's clock")
        assertEquals(listOf("CircleCreated"), created.events.map { it.kind })

        val replay = client.create(ana, "Family", key)
        assertEquals(created.circle.circleId, replay.circle.circleId, "the same key replays, it does not create twice")
        assertEquals(1, client.snapshot(ana).circles.size)
        assertTrue(client.snapshot(ben).circles.isEmpty(), "another account sees nothing")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/circles/${created.circle.circleId}") { auth(ben) }.status)

        val missingKey = client.post("/v1/circles") { auth(ana); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateCircleRequest.serializer(), CreateCircleRequest("X", "Permanent"))) }
        assertEquals(HttpStatusCode.BadRequest, missingKey.status)
        val badKind = client.mutate("/v1/circles", ana, CreateCircleRequest.serializer(), CreateCircleRequest("X", "Weekly"))
        assertEquals(HttpStatusCode.BadRequest, badKind.status)
        val blank = client.mutate("/v1/circles", ana, CreateCircleRequest.serializer(), CreateCircleRequest("   ", "Permanent"))
        assertEquals("InvalidInput", blank.errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/circles").status)
    }

    @Test
    fun `a link invitation is redeemed by exactly one person, who waits for confirmation`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.create(ana).circle
        // Each step at its own time: the last assertion reads the outbox in order of time.
        clock.advance(1)
        val invitation = client.invite(ana, circle.circleId)
        assertEquals("Pending", invitation.invitation.state)
        assertTrue(invitation.token.length >= 32)
        assertFalse(invitation.view.toString().contains(invitation.token), "the view never carries the token")

        // Ana cannot redeem her own link; Ben and Cy race for the single use.
        assertEquals("Invitation:InviterCannotAccept", client.accept(ana, invitation.token).errorReason())
        clock.advance(1)
        val results = coroutineScope { listOf(ben, cy).map { g -> async(Dispatchers.IO) { client.accept(g, invitation.token) } }.awaitAll() }
        assertEquals(1, results.count { it.status == HttpStatusCode.OK }, results.map { it.status }.toString())
        val loser = results.single { it.status != HttpStatusCode.OK }
        assertEquals(HttpStatusCode.Conflict, loser.status)
        assertTrue(loser.errorReason()!!.startsWith("Invitation:"), loser.errorReason())
        val winner = if (results[0].status == HttpStatusCode.OK) ben else cy
        val winnerView = results.single { it.status == HttpStatusCode.OK }.view()
        assertEquals(listOf(winner.accountId), winnerView.memberships.map { it.accountId }, "a pending member sees only their own standing")
        assertEquals("Pending", winnerView.memberships.single().state)
        assertTrue(winnerView.events.isEmpty() && winnerView.invitations.isEmpty())

        val anaView = client.get("/v1/circles/${circle.circleId}") { auth(ana) }.view()
        assertEquals(setOf(ana.accountId to "Active", winner.accountId to "Pending"), anaView.memberships.map { it.accountId to it.state }.toSet())
        assertEquals("Accepted", anaView.invitations.single().state)
        assertEquals(listOf("CircleCreated", "InvitationCreated", "InvitationAccepted"), anaView.events.map { it.kind })

        // Confirmation by the owner activates; the new member then sees everyone and the history.
        clock.advance(1)
        val confirmed = client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${winner.accountId}/confirm", ana).view()
        assertEquals("Active", confirmed.memberships.single { it.accountId == winner.accountId }.state)
        val memberView = client.get("/v1/circles/${circle.circleId}") { auth(winner) }.view()
        assertEquals(2, memberView.memberships.size)
        assertEquals("MemberConfirmed", memberView.events.last().kind)
        val again = client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${winner.accountId}/confirm", ana)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("MembershipTransition:Active>Active", again.errorReason())

        val outbox = backend.db.read { tx -> tx.query("SELECT event_type FROM outbox_events WHERE aggregate_id IN (?, ?) ORDER BY created_at", circle.circleId, invitation.invitation.invitationId) { rs -> rs.getString(1) } }
        assertEquals(listOf("CircleCreated", "InvitationCreated", "InvitationAccepted", "MemberJoined"), outbox)
    }

    @Test
    fun `a targeted invitation reaches its recipient as an invited membership and activates on acceptance`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.create(ana).circle
        val invitation = client.invite(ana, circle.circleId, recipient = ben.accountId)
        val benView = client.snapshot(ben).circles.single()
        assertEquals("Invited", benView.memberships.single().state)
        assertEquals(circle.circleId, benView.circle.circleId)
        assertEquals("Invitation:WrongRecipient", client.accept(cy, invitation.token).errorReason())

        val joined = client.accept(ben, invitation.token).view()
        val mine = joined.memberships.single { it.accountId == ben.accountId }
        assertEquals("Active", mine.state)
        assertEquals(clock.instant(), mine.since)
        assertEquals("InvitationAccepted", joined.events.last().kind)
        assertEquals("Active", joined.events.last().membershipState)
        assertEquals("Invitation:NotPending", client.accept(ben, invitation.token).errorReason())

        // A second targeted invitation can be declined, which erases the invited record.
        val second = client.invite(ana, circle.circleId, recipient = cy.accountId)
        assertEquals(1, client.snapshot(cy).circles.size)
        val declined = client.mutate("/v1/invitations/decline", cy, InvitationTokenRequest.serializer(), InvitationTokenRequest(second.token))
        assertEquals(HttpStatusCode.NoContent, declined.status, declined.bodyAsText())
        assertTrue(client.snapshot(cy).circles.isEmpty())
        assertEquals("Declined", client.get("/v1/circles/${circle.circleId}") { auth(ana) }.view().invitations.single { it.invitationId == second.invitation.invitationId }.state)
        val duplicate = client.mutate("/v1/circles/${circle.circleId}/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
        assertEquals("InvalidInput", duplicate.errorReason(), "an active member cannot be invited again")
        val stranger = client.mutate("/v1/circles/${circle.circleId}/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(UUID.randomUUID().toString()))
        assertEquals(HttpStatusCode.BadRequest, stranger.status)
    }

    @Test
    fun `roles, ownership, leaving, removal and dissolution follow the shared rules`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.create(ana).circle
        for (g in listOf(ben, cy)) client.accept(g, client.invite(ana, circle.circleId, recipient = g.accountId).token).view()

        // A member cannot remove the owner or anyone; an admin can remove a member but not the owner.
        assertEquals("Denied:InsufficientRole", client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${cy.accountId}/remove", ben).errorReason())
        assertEquals(HttpStatusCode.Forbidden, client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${ana.accountId}/remove", ben).status)
        assertEquals("Admin", client.mutate("/v1/circles/${circle.circleId}/members/${ben.accountId}/role", ana, ChangeRoleRequest.serializer(), ChangeRoleRequest("Admin")).view().memberships.single { it.accountId == ben.accountId }.role)
        assertEquals("Denied:CannotActOnOwner", client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${ana.accountId}/remove", ben).errorReason())
        val toOwner = client.mutate("/v1/circles/${circle.circleId}/members/${cy.accountId}/role", ana, ChangeRoleRequest.serializer(), ChangeRoleRequest("Owner"))
        assertEquals("InvalidInput", toOwner.errorReason(), "ownership never moves through a role edit")
        assertEquals("Denied:OwnerMustTransferFirst", client.mutate<Unit>("/v1/circles/${circle.circleId}/leave", ana).errorReason())

        // Ownership transfer is one commit: exactly one owner before, during (the unique index) and after.
        val transferred = client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${ben.accountId}/transfer-ownership", ana).view()
        assertEquals(mapOf(ana.accountId to "Admin", ben.accountId to "Owner", cy.accountId to "Member"), transferred.memberships.associate { it.accountId to it.role })
        assertEquals(1L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM memberships WHERE circle_id = ? AND role = 'Owner'", UUID.fromString(circle.circleId)) { rs -> rs.getLong(1) } })
        assertEquals("Denied:InsufficientRole", client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${cy.accountId}/transfer-ownership", ana).errorReason())

        // The former owner may now leave; the new owner removes the last member and dissolves.
        val left = client.mutate<Unit>("/v1/circles/${circle.circleId}/leave", ana).view()
        assertEquals("Left", left.memberships.single { it.accountId == ana.accountId }.state)
        assertTrue(client.snapshot(ana).circles.isEmpty(), "a left circle leaves the snapshot")
        assertEquals(HttpStatusCode.Forbidden, client.mutate("/v1/circles/${circle.circleId}/rename", ana, com.cirava.contract.v1.RenameCircleRequest.serializer(), com.cirava.contract.v1.RenameCircleRequest("Nope")).status)
        val removed = client.mutate<Unit>("/v1/circles/${circle.circleId}/members/${cy.accountId}/remove", ben).view()
        assertEquals("Removed", removed.memberships.single { it.accountId == cy.accountId }.state)
        assertTrue(client.snapshot(cy).circles.isEmpty())
        val dissolved = client.mutate<Unit>("/v1/circles/${circle.circleId}/dissolve", ben).view()
        assertEquals("Dissolved", dissolved.circle.lifecycle)
        assertEquals("Expired", dissolved.memberships.single { it.accountId == ben.accountId }.state)
        assertTrue(client.snapshot(ben).circles.isEmpty())
        val kinds = backend.db.read { tx -> tx.query("SELECT kind FROM circle_events WHERE circle_id = ? ORDER BY seq", UUID.fromString(circle.circleId)) { rs -> rs.getString(1) } }
        assertEquals(listOf("CircleCreated", "InvitationCreated", "InvitationAccepted", "InvitationCreated", "InvitationAccepted", "MemberRoleChanged", "OwnershipTransferred", "MemberLeft", "MemberRemoved", "MembershipExpired", "CircleDissolved"), kinds)
    }

    @Test
    fun `invitations expire, can be revoked by an admin but not a member, and a temporary circle ends on the server's clock`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.create(ana).circle
        client.accept(ben, client.invite(ana, circle.circleId, recipient = ben.accountId).token).view()
        val link = client.invite(ana, circle.circleId)
        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/invitations/${link.invitation.invitationId}") { auth(ben) }.status)
        assertEquals("Revoked", client.delete("/v1/invitations/${link.invitation.invitationId}") { auth(ana) }.view().invitations.single { it.invitationId == link.invitation.invitationId }.state)
        assertEquals(HttpStatusCode.Conflict, client.delete("/v1/invitations/${link.invitation.invitationId}") { auth(ana) }.status)

        val stale = client.invite(ana, circle.circleId)
        clock.advance(8L * 24 * 3600)
        val cy = signIn(client, "cy")
        assertEquals("Invitation:Expired", client.accept(cy, stale.token).errorReason())

        // Eight days on, Ana's access token has long expired; a fresh session, the same account.
        val ana2 = signIn(client, "ana")
        val trip = client.mutate("/v1/circles", ana2, CreateCircleRequest.serializer(), CreateCircleRequest("Trip", "Temporary", clock.instant().plusSeconds(3600))).view()
        assertEquals("Temporary", trip.circle.kind)
        clock.advance(600)
        assertEquals("Active", client.get("/v1/circles/${trip.circle.circleId}") { auth(ana2) }.view().circle.lifecycle)
        clock.advance(3001)
        val ana3 = signIn(client, "ana") // the 15-minute access token died with the jump; the circle's clock did not
        assertEquals("Expired", client.get("/v1/circles/${trip.circle.circleId}") { auth(ana3) }.view().circle.lifecycle, "effective at read time")
        assertEquals(1, backend.circles.expireDue())
        assertEquals(0, backend.circles.expireDue())
        assertTrue(client.snapshot(ana3).circles.none { it.circle.circleId == trip.circle.circleId }, "recorded expiry ends the memberships")
        val past = client.mutate("/v1/circles", ana3, CreateCircleRequest.serializer(), CreateCircleRequest("Late", "Temporary", clock.instant().minusSeconds(1)))
        assertEquals("InvalidInput", past.errorReason())
    }

    @Test
    fun `an account that is deleted takes its memberships with it and never its circles' history for others`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.create(ana).circle
        client.accept(ben, client.invite(ana, circle.circleId, recipient = ben.accountId).token).view()
        client.delete("/v1/account") { auth(ben) }
        clock.advance(8L * 24 * 3600)
        assertEquals(1, backend.accounts.purgeDueDeletions())
        val view = client.get("/v1/circles/${circle.circleId}") { auth(IdentityClient.signIn(client, sink, "ana@example.com", IdentityClient.device("device-test-ana-2", "ana")).session) }.view()
        assertEquals(listOf(ana.accountId), view.memberships.map { it.accountId })
        assertNotNull(view.events.firstOrNull { it.kind == "InvitationAccepted" }, "the circle's history stays")
    }
}
