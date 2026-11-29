package com.cirava.backend.trust

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.BlockRequest
import com.cirava.contract.v1.BlockResponse
import com.cirava.contract.v1.BlockedPeopleResponse
import com.cirava.contract.v1.CallMedia
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.MessagingReasons
import com.cirava.contract.v1.PeopleResponse
import com.cirava.contract.v1.ReactRequest
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartCallRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Blocking, as approved (docs/security/blocking-policy.md, 2026-11-29): direct words and calls stop both ways, the
 * blocker's photo and location stop reaching the blocked person, circle life and the blocked person's own sharing do
 * not change, and none of it can be got round with a direct request.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BlockFlowTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val offer = "v=0\r\no=- 1 2 IN IP4 192.168.18.142\r\ns=-\r\nt=0 0\r\na=candidate:1 1 udp 2122260223 192.168.18.142 40000 typ host\r\n"

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-blk-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

    private suspend fun HttpClient.family(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    private suspend fun HttpClient.direct(from: SessionGrant, to: SessionGrant): HttpResponse = post("/v1/conversations/direct/${to.accountId}") { auth(from); idempotent() }

    private suspend fun HttpClient.send(from: SessionGrant, conversation: String, body: String, clientId: String = UUID.randomUUID().toString()): HttpResponse =
        post("/v1/conversations/$conversation/messages") {
            auth(from); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(clientId, UUID.randomUUID().toString(), body, clock.instant())))
        }

    private suspend fun HttpClient.block(by: SessionGrant, who: SessionGrant): HttpResponse =
        post("/v1/blocks") { auth(by); contentType(ContentType.Application.Json); setBody(json.encodeToString(BlockRequest.serializer(), BlockRequest(who.accountId))) }

    private suspend fun HttpClient.share(granter: SessionGrant, circle: String, recipient: SessionGrant): HttpResponse =
        post("/v1/circles/$circle/location-grants") { auth(granter); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(recipient.accountId, null))) }

    private fun liveGrants(from: SessionGrant, to: SessionGrant): Long = runBlocking {
        backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM location_grants WHERE granter = ?::uuid AND recipient = ?::uuid AND state = 'Granted'", from.accountId, to.accountId) { it.getLong(1) }!! }
    }

    private fun png(): ByteArray {
        val img = java.awt.image.BufferedImage(120, 120, java.awt.image.BufferedImage.TYPE_INT_RGB)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Test
    fun `direct words stop both ways, history stays readable, and unblocking restores them`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben).parse(ConversationResponseBody.serializer()).conversation.conversationId
        val earlier = UUID.randomUUID().toString()
        assertTrue(client.send(ben, chat, "hello", earlier).status.value in 200..299)

        assertEquals(HttpStatusCode.OK, client.block(ana, ben).status)
        val fromBen = client.send(ben, chat, "why?")
        assertEquals(HttpStatusCode.Forbidden, fromBen.status)
        assertTrue(fromBen.bodyAsText().contains(MessagingReasons.PERSON_UNAVAILABLE), "the blocked person is told 'unavailable', not 'blocked'")
        assertFalse(fromBen.bodyAsText().contains("block", ignoreCase = true))
        assertEquals(HttpStatusCode.Forbidden, client.send(ana, chat, "last word").status, "a block is not a way to have the last word")
        // A new conversation is the same pair, and refused.
        assertEquals(HttpStatusCode.Forbidden, client.direct(ben, ana).status)
        // Reactions and edits are new words too.
        val react = client.post("/v1/conversations/$chat/messages/$earlier/reactions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json); setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), "👍")))
        }
        assertEquals(HttpStatusCode.Forbidden, react.status)
        // History stays: both can still read what was said.
        assertEquals(HttpStatusCode.OK, client.get("/v1/conversations/$chat/messages") { auth(ana) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/conversations/$chat/messages") { auth(ben) }.status)

        assertEquals(HttpStatusCode.OK, client.delete("/v1/blocks/${ben.accountId}") { auth(ana) }.status)
        assertTrue(client.send(ben, chat, "sorry").status.value in 200..299)
    }

    @Test
    fun `the blocker's location stops reaching the blocked person, and only the blocker's`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        assertEquals(HttpStatusCode.Created, client.share(ana, circle, ben).status)
        assertEquals(HttpStatusCode.Created, client.share(ben, circle, ana).status)

        val blocked = client.block(ana, ben).parse(BlockResponse.serializer())
        assertEquals(1, blocked.stoppedSharingIn)
        assertEquals(0L, liveGrants(ana, ben), "Ana's grant to Ben ended (B9)")
        assertEquals(1L, liveGrants(ben, ana), "Ben's own grant to Ana is his consent and stays (B11)")
        val audited = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM location_audit WHERE actor = ?::uuid AND action = 'ShareRevoked'", ana.accountId) { it.getLong(1) }!! }
        assertEquals(1L, audited)
        // No new grant to him while blocked; after unblocking she may share again, by choice.
        assertEquals(HttpStatusCode.BadRequest, client.share(ana, circle, ben).status)
        client.delete("/v1/blocks/${ben.accountId}") { auth(ana) }
        assertEquals(0L, liveGrants(ana, ben), "unblocking restores nothing by itself")
        assertEquals(HttpStatusCode.Created, client.share(ana, circle, ben).status)
    }

    @Test
    fun `the blocked person stops seeing the blocker's photo, the blocker keeps seeing theirs`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile/photo") { auth(ana); contentType(ContentType.Image.PNG); setBody(png()) }.status)
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile/photo") { auth(ben); contentType(ContentType.Image.PNG); setBody(png()) }.status)
        client.block(ana, ben)

        val bensView = client.get("/v1/people") { auth(ben) }.parse(PeopleResponse.serializer()).photos
        assertFalse(bensView.containsKey(ana.accountId))
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/people/${ana.accountId}/photo") { auth(ben) }.status)
        val anasView = client.get("/v1/people") { auth(ana) }.parse(PeopleResponse.serializer()).photos
        assertTrue(anasView.containsKey(ben.accountId), "Q1: the blocker can still see (and report) the photo")
        assertEquals(HttpStatusCode.OK, client.get("/v1/people/${ben.accountId}/photo") { auth(ana) }.status)
    }

    @Test
    fun `calls are refused, and a call ringing when the block happens ends`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben).parse(ConversationResponseBody.serializer()).conversation.conversationId
        val ringing = UUID.randomUUID().toString()
        val start = client.post("/v1/calls") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(StartCallRequest.serializer(), StartCallRequest(ringing, chat, CallMedia.AUDIO, offer))) }
        assertTrue(start.status.value in 200..299, start.bodyAsText())

        client.block(ana, ben)
        val state = backend.db.read { tx -> tx.queryOne("SELECT state FROM calls WHERE id = ?::uuid", ringing) { it.getString(1) }!! }
        assertTrue(state !in setOf("Ringing", "Active"), "the ringing call ended: $state")
        val again = client.post("/v1/calls") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(StartCallRequest.serializer(), StartCallRequest(UUID.randomUUID().toString(), chat, CallMedia.AUDIO, offer))) }
        assertTrue(again.status == HttpStatusCode.Forbidden || again.status == HttpStatusCode.NotFound, "${again.status}")
    }

    @Test
    fun `circle life is unchanged, and the blocked person cannot invite the blocker`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        client.block(ana, ben)
        // B5: the circle conversation still takes words from both.
        val group = client.post("/v1/circles/$circle/conversation") { auth(ben); idempotent() }.parse(ConversationResponseBody.serializer()).conversation.conversationId
        assertTrue(client.send(ben, group, "dinner at 8").status.value in 200..299)
        assertTrue(client.send(ana, group, "ok").status.value in 200..299)
        // Membership is untouched: both still in the circle.
        val members = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM memberships WHERE circle_id = ?::uuid AND state = 'Active'", circle) { it.getLong(1) }!! }
        assertEquals(3L, members)
        // B19: Ben's own circle cannot invite Ana.
        val bens = client.mutate("/v1/circles", ben, CreateCircleRequest.serializer(), CreateCircleRequest("Ben's", "Permanent")).parse(CircleMutationResponse.serializer()).view.circle.circleId
        val invite = client.mutate("/v1/circles/$bens/invitations", ben, CreateInvitationRequest.serializer(), CreateInvitationRequest(ana.accountId))
        assertEquals(HttpStatusCode.BadRequest, invite.status)
        assertFalse(invite.bodyAsText().contains("block", ignoreCase = true))
        assertTrue(client.mutate("/v1/circles/$bens/invitations", ben, CreateInvitationRequest.serializer(), CreateInvitationRequest(cy.accountId)).status.value in 200..299)
    }

    @Test
    fun `a block is the blocker's own - listed for them, idempotent, invisible to others, and not for strangers`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "zed")
        client.family(ana, ben)
        assertEquals(HttpStatusCode.OK, client.block(ana, ben).status)
        assertEquals(HttpStatusCode.OK, client.block(ana, ben).status, "blocking twice is the same block")
        assertEquals(1L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM blocks") { it.getLong(1) }!! })
        val list = client.get("/v1/blocks") { auth(ana) }.parse(BlockedPeopleResponse.serializer()).people
        assertEquals(listOf(ben.accountId), list.map { it.accountId })
        assertTrue(client.get("/v1/blocks") { auth(ben) }.parse(BlockedPeopleResponse.serializer()).people.isEmpty(), "Ben sees no trace of it")
        // The export is pretty-printed: read it, don't match its text (the old string check could never fail).
        val bens = json.parseToJsonElement(client.get("/v1/account/export") { auth(ben) }.bodyAsText()).jsonObject["sections"]!!.jsonObject
        assertTrue(bens["peopleYouBlocked"]!!.jsonArray.isEmpty(), "Ben's export has no block")
        val anas = json.parseToJsonElement(client.get("/v1/account/export") { auth(ana) }.bodyAsText()).jsonObject["sections"]!!.jsonObject
        assertEquals(1, anas["peopleYouBlocked"]!!.jsonArray.size, "Ana's has hers")

        assertEquals(HttpStatusCode.NotFound, client.block(ana, stranger).status, "nobody Ana cannot see")
        assertEquals(HttpStatusCode.BadRequest, client.block(ana, ana).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/blocks").status)
        // Ben cannot remove Ana's block: unblocking is per blocker, so his request changes nothing.
        client.delete("/v1/blocks/${ana.accountId}") { auth(ben) }
        assertEquals(1L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM blocks") { it.getLong(1) }!! })
        assertTrue(client.get("/v1/account/export") { auth(ana) }.bodyAsText().contains(ben.accountId))
    }

    @Test
    fun `a second phone or an old session meets the same block`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben).parse(ConversationResponseBody.serializer()).conversation.conversationId
        val bensSecondPhone = IdentityClient.signIn(client, sink, "ben@example.com", IdentityClient.device("device-blk-ben-2", "ben")).session
        client.block(ana, ben)
        assertEquals(HttpStatusCode.Forbidden, client.send(bensSecondPhone, chat, "from my other phone").status)
        assertEquals(HttpStatusCode.Forbidden, client.send(ben, chat, "from the first").status)
    }

    @Test
    fun `unblocking gives the photo back to the person who was blocked`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        client.put("/v1/account/profile/photo") { auth(ana); contentType(ContentType.Image.PNG); setBody(png()) }
        client.block(ana, ben)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/people/${ana.accountId}/photo") { auth(ben) }.status)
        client.delete("/v1/blocks/${ben.accountId}") { auth(ana) }
        assertEquals(HttpStatusCode.OK, client.get("/v1/people/${ana.accountId}/photo") { auth(ben) }.status)
        assertTrue(client.get("/v1/people") { auth(ben) }.parse(PeopleResponse.serializer()).photos.containsKey(ana.accountId))
    }
}
