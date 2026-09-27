package com.cirava.backend.messaging

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AcknowledgeRequest
import com.cirava.contract.v1.ConversationSyncPage
import com.cirava.contract.v1.ConversationsResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.EditMessageRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.MarkReadRequest
import com.cirava.contract.v1.MessageResponse
import com.cirava.contract.v1.MessagingChangeKinds
import com.cirava.contract.v1.MessagingLimits
import com.cirava.contract.v1.MessagesPage
import com.cirava.contract.v1.ReactRequest
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.SendMessageRequest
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Messaging end to end (docs/adr/0045).
 *
 * What these check is the product's promises rather than CRUD: that a retry is not a second
 * message, that two devices agree on an order neither of them chose, that an edit built on a stale
 * read is refused instead of silently winning, that a message from before somebody joined stays
 * theirs to not see, and that nothing claims a recipient received anything they did not say they
 * received.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MessagingFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-msg-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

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

    private suspend fun HttpClient.circleConversation(grant: SessionGrant, circle: String): String {
        val r = post("/v1/circles/$circle/conversation") { auth(grant); idempotent() }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId
    }

    private suspend fun HttpClient.send(
        grant: SessionGrant,
        conversation: String,
        body: String,
        clientMessageId: String = UUID.randomUUID().toString()
    ): HttpResponse = post("/v1/conversations/$conversation/messages") {
        auth(grant); idempotent(); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(clientMessageId, UUID.randomUUID().toString(), body, clock.instant())))
    }

    private suspend fun HttpClient.historyOf(grant: SessionGrant, conversation: String, limit: Int? = null, before: String? = null): MessagesPage {
        val query = listOfNotNull(limit?.let { "limit=$it" }, before?.let { "before=$it" }).joinToString("&")
        val r = get("/v1/conversations/$conversation/messages" + if (query.isEmpty()) "" else "?$query") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(MessagesPage.serializer())
    }

    private suspend fun HttpClient.syncOf(grant: SessionGrant, conversation: String, after: Long = 0, limit: Int? = null): ConversationSyncPage {
        val query = listOfNotNull("after=$after", limit?.let { "limit=$it" }).joinToString("&")
        val r = get("/v1/conversations/$conversation/sync?$query") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(ConversationSyncPage.serializer())
    }

    // ---- identity and order -----------------------------------------------------------------------

    @Test
    fun `a retried send is the same message, not a second one saying the same thing`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()

        val first = client.send(ana, conversation, "Are you home?", clientId)
        assertEquals(HttpStatusCode.Created, first.status, first.bodyAsText())
        val created = first.parse(MessageResponse.serializer())
        assertFalse(created.duplicate)

        // The device never heard the first answer and tries again with the same id it generated.
        val retry = client.send(ana, conversation, "Are you home?", clientId)
        assertEquals(HttpStatusCode.OK, retry.status, "a retry is not a creation")
        val again = retry.parse(MessageResponse.serializer())
        assertTrue(again.duplicate, "and the server says so rather than leaving it to be guessed")
        assertEquals(created.message.sequence, again.message.sequence, "with the position it already had")
        assertEquals(1, client.historyOf(ben, conversation).messages.size, "one message, once")
    }

    @Test
    fun `order is the server's, and a device with a wrong clock cannot change it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)

        assertEquals(HttpStatusCode.Created, client.send(ana, conversation, "first").status)
        // Ben's phone believes it is last week. The message is still second, because the sender's
        // clock is recorded and never used to sort.
        val pastDevice = client.post("/v1/conversations/$conversation/messages") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "second",
                clock.instant().minusSeconds(7 * 24 * 3600)
            )))
        }
        assertEquals(HttpStatusCode.Created, pastDevice.status, pastDevice.bodyAsText())

        val bodies = client.historyOf(ana, conversation).messages.map { it.body }
        assertEquals(listOf("first", "second"), bodies, "server order, not device order")
        val sequences = client.historyOf(ana, conversation).messages.map { it.sequence }
        assertEquals(sequences.sorted(), sequences, "and it is monotonic")
        assertTrue(sequences.distinct().size == sequences.size, "and never allocated twice")
    }

    @Test
    fun `the sender's own clock is kept, and is not what anybody renders`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val conversation = client.circleConversation(ana, family)
        val deviceTime = clock.instant().minusSeconds(3600)

        client.post("/v1/conversations/$conversation/messages") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "hello", deviceTime
            )))
        }

        val message = client.historyOf(ana, conversation).messages.single()
        assertEquals(deviceTime, message.clientCreatedAt, "the record of what the phone believed")
        assertEquals(clock.instant(), message.createdAt, "and the server's own time beside it")
    }

    // ---- authorization ----------------------------------------------------------------------------

    @Test
    fun `a circle conversation is the circle's, and nobody else's`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "stranger")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "dinner at seven")

        assertEquals(1, client.historyOf(ben, conversation).messages.size)
        // Absent, not forbidden: a 403 on an id still confirms the id exists.
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/conversations/$conversation/messages") { auth(stranger) }.status)
        assertEquals(HttpStatusCode.NotFound, client.send(stranger, conversation, "let me in").status)
    }

    @Test
    fun `editing and deleting belong to the sender, and the rule says so`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "seven o'clock", clientId)

        val benEdit = client.post("/v1/conversations/$conversation/messages/$clientId") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditMessageRequest.serializer(), EditMessageRequest(UUID.randomUUID().toString(), "eight o'clock", 0)))
        }
        assertEquals(HttpStatusCode.Forbidden, benEdit.status, benEdit.bodyAsText())
        assertTrue(benEdit.bodyAsText().contains("NotTheSender"), benEdit.bodyAsText())

        assertEquals(HttpStatusCode.Forbidden, client.delete("/v1/conversations/$conversation/messages/$clientId") { auth(ben); idempotent() }.status)
        assertEquals("seven o'clock", client.historyOf(ben, conversation).messages.single().body, "untouched")
    }

    @Test
    fun `a stale edit is refused, never merged`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "seven", clientId)

        suspend fun edit(body: String, ifRevision: Int) = client.post("/v1/conversations/$conversation/messages/$clientId") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditMessageRequest.serializer(), EditMessageRequest(UUID.randomUUID().toString(), body, ifRevision)))
        }

        assertEquals(HttpStatusCode.OK, edit("eight", 0).status)
        // A second device that still thinks it is revision 0 is told, not obeyed.
        val stale = edit("nine", 0)
        assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
        assertTrue(stale.bodyAsText().contains("StaleEdit"))
        assertEquals("eight", client.historyOf(ana, conversation).messages.single().body)
    }

    @Test
    fun `deleting for everyone leaves a tombstone in its place`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "ignore that", clientId)
        client.send(ana, conversation, "the real one")

        assertEquals(HttpStatusCode.OK, client.delete("/v1/conversations/$conversation/messages/$clientId") { auth(ana); idempotent() }.status)
        // Idempotent: asking twice is the same deletion.
        assertEquals(HttpStatusCode.OK, client.delete("/v1/conversations/$conversation/messages/$clientId") { auth(ana); idempotent() }.status)

        val seen = client.historyOf(ben, conversation).messages
        assertEquals(2, seen.size, "the tombstone keeps its place in the order")
        val tomb = seen.single { it.messageId == clientId }
        assertEquals("", tomb.body, "and loses its words")
        assertNotNull(tomb.deletedAt)
    }

    @Test
    fun `one reaction per person, and withdrawing is deterministic`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "we got the house", clientId)

        suspend fun react(grant: SessionGrant, emoji: String?) = client.post("/v1/conversations/$conversation/messages/$clientId/reactions") {
            auth(grant); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), emoji)))
        }

        assertEquals(HttpStatusCode.NoContent, react(ben, "❤️").status)
        assertEquals(HttpStatusCode.NoContent, react(ben, "❤️").status, "the same twice is still one")
        assertEquals(1, client.historyOf(ana, conversation).messages.single().reactions.size)

        assertEquals(HttpStatusCode.NoContent, react(ben, "👍").status)
        val changed = client.historyOf(ana, conversation).messages.single().reactions
        assertEquals(1, changed.size, "a second reaction replaces the first")
        assertEquals("👍", changed.single().emoji)

        assertEquals(HttpStatusCode.NoContent, react(ben, null).status)
        assertTrue(client.historyOf(ana, conversation).messages.single().reactions.isEmpty())

        // Anything outside the fixed vocabulary is refused rather than stored.
        val odd = react(ben, "🦆")
        assertEquals(HttpStatusCode.BadRequest, odd.status, odd.bodyAsText())
    }

    // ---- history, sync and delivery ----------------------------------------------------------------

    @Test
    fun `history is a bounded window with a cursor, and the cursor stops when it should`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val family = client.family(ana)
        val conversation = client.circleConversation(ana, family)
        repeat(5) { client.send(ana, conversation, "line $it") }

        val newest = client.historyOf(ana, conversation, limit = 2)
        assertEquals(2, newest.messages.size)
        assertEquals(listOf("line 3", "line 4"), newest.messages.map { it.body }, "oldest-first inside the page")
        assertNotNull(newest.olderCursor, "there is more above")

        val older = client.historyOf(ana, conversation, limit = 2, before = newest.olderCursor)
        assertEquals(listOf("line 1", "line 2"), older.messages.map { it.body })

        val first = client.historyOf(ana, conversation, limit = 2, before = older.olderCursor)
        assertEquals(listOf("line 0"), first.messages.map { it.body })
        assertNull(first.olderCursor, "a cursor that would return nothing is not offered")
    }

    @Test
    fun `an empty conversation is empty rather than an error`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val conversation = client.circleConversation(ana, client.family(ana))

        assertTrue(client.historyOf(ana, conversation).messages.isEmpty())
        assertNull(client.historyOf(ana, conversation).olderCursor)
        val page = client.syncOf(ana, conversation)
        assertTrue(page.messages.isEmpty())
        assertFalse(page.hasMore)
    }

    @Test
    fun `sync carries every kind of change under one cursor`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "seven", clientId)

        // Ben catches up, then everything happens while he is away.
        val caughtUp = client.syncOf(ben, conversation)
        assertEquals(1, caughtUp.messages.size)
        val cursor = caughtUp.nextCursor!!.toLong()

        client.post("/v1/conversations/$conversation/messages/$clientId") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditMessageRequest.serializer(), EditMessageRequest(UUID.randomUUID().toString(), "eight", 0)))
        }
        client.send(ana, conversation, "and bring bread")
        client.post("/v1/conversations/$conversation/messages/$clientId/reactions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), "👍")))
        }

        val page = client.syncOf(ben, conversation, after = cursor)
        assertEquals(1, page.messages.size, "the new message")
        assertEquals(1, page.edits.size, "the edit")
        assertEquals(1, page.reactions.size, "the reaction")
        assertEquals("eight", page.edits.single().body)
        // Every change took a sequence from the same allocator, so one cursor covers all of them.
        val sequences = page.messages.map { it.sequence } + page.edits.map { it.sequence } + page.reactions.map { it.sequence }
        assertTrue(sequences.all { it > cursor }, "and none of them is behind the cursor")
        assertEquals(sequences.size, sequences.distinct().size, "each with its own position")
    }

    @Test
    fun `nothing is Delivered until a device says it arrived`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "on my way", clientId)

        assertFalse(client.historyOf(ana, conversation).messages.single().acknowledged, "sent is not delivered")

        val ack = client.post("/v1/conversations/$conversation/acknowledge") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AcknowledgeRequest.serializer(), AcknowledgeRequest(listOf(clientId))))
        }
        assertEquals(HttpStatusCode.NoContent, ack.status, ack.bodyAsText())
        assertTrue(client.historyOf(ana, conversation).messages.single().acknowledged, "now, and only now")

        // Acknowledging one's own message is meaningless rather than an error, and changes nothing.
        val own = client.post("/v1/conversations/$conversation/acknowledge") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AcknowledgeRequest.serializer(), AcknowledgeRequest(listOf(clientId))))
        }
        assertEquals(HttpStatusCode.NoContent, own.status)
    }

    @Test
    fun `a read position is the reader's own until they choose to share it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "did you see this?", clientId)

        suspend fun read(share: Boolean) = client.post("/v1/conversations/$conversation/read") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MarkReadRequest.serializer(), MarkReadRequest(UUID.randomUUID().toString(), clientId, share)))
        }

        assertEquals(HttpStatusCode.NoContent, read(share = false).status)
        suspend fun anaSeesBensPosition(): String? = client.get("/v1/conversations/$conversation") { auth(ana) }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer())
            .conversation.members.single { it.accountId == ben.accountId }.lastReadMessageId
        assertNull(anaSeesBensPosition(), "read receipts are off by default and the server keeps them off")

        suspend fun bensOwnPosition(): String? = client.get("/v1/conversations/$conversation") { auth(ben) }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.myLastReadMessageId
        assertEquals(clientId, bensOwnPosition(), "his own position is his to see")

        assertEquals(HttpStatusCode.NoContent, read(share = true).status)
        assertEquals(clientId, anaSeesBensPosition(), "and only once he said so")
    }

    @Test
    fun `a replayed read position is accepted and ignored rather than refused`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val firstId = UUID.randomUUID().toString()
        client.send(ana, conversation, "one", firstId)
        val secondId = UUID.randomUUID().toString()
        client.send(ana, conversation, "two", secondId)

        suspend fun read(upTo: String) = client.post("/v1/conversations/$conversation/read") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MarkReadRequest.serializer(), MarkReadRequest(UUID.randomUUID().toString(), upTo, true)))
        }

        assertEquals(HttpStatusCode.NoContent, read(secondId).status)
        // A phone draining a queue after a tunnel is not making a mistake; it is simply behind.
        assertEquals(HttpStatusCode.NoContent, read(firstId).status)
        val position = client.get("/v1/conversations/$conversation") { auth(ben) }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.myLastReadMessageId
        assertEquals(secondId, position, "and the position never moves backwards")
    }

    // ---- direct conversations and membership --------------------------------------------------------

    @Test
    fun `a direct conversation is one conversation, whichever end asks for it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)

        val mine = client.post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }
        assertEquals(HttpStatusCode.OK, mine.status, mine.bodyAsText())
        val id = mine.parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId

        val theirs = client.post("/v1/conversations/direct/${ana.accountId}") { auth(ben); idempotent() }
        assertEquals(HttpStatusCode.OK, theirs.status, theirs.bodyAsText())
        assertEquals(id, theirs.parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId,
            "order-free: one key, one conversation")
        assertEquals(1, client.get("/v1/conversations") { auth(ana) }.parse(ConversationsResponse.serializer()).conversations.count { it.kind == "Direct" })

        // And it has no circle, so it does not end when the circle that introduced them does.
        assertNull(theirs.parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.circleId)
    }

    @Test
    fun `a direct conversation needs a shared circle to open, and a stranger has none`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val stranger = signIn(client, "stranger")
        client.family(ana)

        val attempt = client.post("/v1/conversations/direct/${stranger.accountId}") { auth(ana); idempotent() }
        assertEquals(HttpStatusCode.Forbidden, attempt.status, attempt.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, client.post("/v1/conversations/direct/${ana.accountId}") { auth(ana); idempotent() }.status)
    }

    @Test
    fun `somebody who joins later gets the conversation, not its history`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "before ben")

        // Ben joins the circle now. The conversation is reconciled from the circle on the next open.
        val inv = client.mutate("/v1/circles/$family/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
            .parse(CreateInvitationResponse.serializer())
        client.mutate("/v1/invitations/accept", ben, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
        clock.advance(60)
        assertEquals(conversation, client.circleConversation(ben, family))
        client.send(ana, conversation, "after ben")

        assertEquals(listOf("after ben"), client.historyOf(ben, conversation).messages.map { it.body },
            "join-forward: what was said before he arrived was not said to him")
        assertEquals(2, client.historyOf(ana, conversation).messages.size, "and Ana still has all of it")
    }

    @Test
    fun `leaving stops the future without rewriting the past`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "while he was here")

        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/conversations/$conversation/membership") { auth(ben); idempotent() }.status)
        client.send(ana, conversation, "after he left")

        // He is no longer a member, so the conversation reads as absent to him.
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/conversations/$conversation/messages") { auth(ben) }.status)
        assertEquals(HttpStatusCode.NotFound, client.send(ben, conversation, "still here?").status)
        assertEquals(2, client.historyOf(ana, conversation).messages.size, "and nothing of his was removed")
    }

    @Test
    fun `losing the circle loses the circle conversation`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "hello")
        assertEquals(1, client.historyOf(ben, conversation).messages.size)

        assertEquals(HttpStatusCode.OK, client.mutate<String>("/v1/circles/$family/members/${ben.accountId}/remove", ana).status)

        // The circle membership is the authority for a circle conversation, so the answer changes
        // without anybody having to remember to update the conversation as well.
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/conversations/$conversation/messages") { auth(ben) }.status)
    }

    // ---- validation ---------------------------------------------------------------------------------

    @Test
    fun `a message has to say something, and cannot say too much`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val conversation = client.circleConversation(ana, client.family(ana))

        assertEquals(HttpStatusCode.BadRequest, client.send(ana, conversation, "   ").status)
        assertEquals(HttpStatusCode.BadRequest, client.send(ana, conversation, "x".repeat(2001)).status)
        assertEquals(HttpStatusCode.Created, client.send(ana, conversation, "x".repeat(2000)).status)
    }

    @Test
    fun `a page cannot be asked for unbounded`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val conversation = client.circleConversation(ana, client.family(ana))
        repeat(3) { client.send(ana, conversation, "line $it") }

        // A limit past the maximum is clamped rather than refused: the caller gets an answer, and
        // the server keeps the bound.
        val page = client.historyOf(ana, conversation, limit = 100_000)
        assertEquals(3, page.messages.size)
        assertTrue(client.syncOf(ana, conversation, limit = 100_000).messages.isNotEmpty())
    }

    // ---- realtime and wake-ups (docs/adr/0045) ---------------------------------------------------

    /** The outbox rows a conversation produced: the durable record that a wake-up is owed. */
    private suspend fun wakeUpsFor(conversation: String): List<Pair<String, String>> = backend.db.read { tx ->
        tx.query(
            "SELECT event_type, payload FROM outbox_events WHERE aggregate_type = 'Conversation' AND aggregate_id = ?",
            conversation
        ) { rs -> rs.getString("event_type") to rs.getString("payload") }
    }

    private fun openSocket(grant: SessionGrant) = backend.realtime.open(
        com.cirava.backend.sessions.Actor(UUID.fromString(grant.accountId), UUID.randomUUID(), "device-msg"),
        clock.instant()
    )

    @Test
    fun `a message reaches the other phone without it asking, and carries no words`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)

        val bens = openSocket(ben)
        client.send(ana, conversation, "dinner at seven")
        val frames = generateSequence { bens.outbound.tryReceive().getOrNull() }.toList()
        backend.realtime.close(bens)

        val messaging = frames.filterIsInstance<RealtimeServerFrame.Messaging>()
        assertEquals(1, messaging.size, "one nudge for one message")
        val frame = messaging.single()
        assertEquals(conversation, frame.conversationId)
        assertEquals("message", frame.kind)
        assertTrue(frame.sequence > 0, "the frame carries a position: ${frame.sequence}")
        // What Ben may read is decided when he reads it, not by what a socket pushed. Asserted as
        // text, so a field carrying a body could not be added without this failing.
        assertFalse(frame.toString().contains("dinner"), "no body in a frame: $frame")
    }

    @Test
    fun `a phone is not woken about what it just sent`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)

        val hers = openSocket(ana)
        client.send(ana, conversation, "hello")
        val frames = generateSequence { hers.outbound.tryReceive().getOrNull() }.toList()
        backend.realtime.close(hers)

        assertTrue(frames.filterIsInstance<RealtimeServerFrame.Messaging>().isEmpty(), "no frame for one's own message")
    }

    @Test
    fun `a direct conversation reaches the other person, with no circle to subscribe to`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val direct = client.post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId

        // This is the case the existing realtime path could not express: delivery everywhere else is
        // addressed to a circle a connection subscribed to, and a direct conversation has none.
        val bens = openSocket(ben)
        client.send(ana, direct, "just between us")
        val frames = generateSequence { bens.outbound.tryReceive().getOrNull() }.toList()
        backend.realtime.close(bens)

        assertEquals(1, frames.filterIsInstance<RealtimeServerFrame.Messaging>().size)
        assertEquals(direct, frames.filterIsInstance<RealtimeServerFrame.Messaging>().single().conversationId)
    }

    @Test
    fun `a message owes a wake-up, and it names the conversation without quoting it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)

        client.send(ana, conversation, "the surprise is a puppy")

        val events = wakeUpsFor(conversation)
        assertEquals(1, events.size, "one durable event for one message")
        assertEquals("MessageSent", events.single().first)
        val payload = events.single().second
        // Ids and a sequence, never the words. An outbox row must not become a second copy of the
        // conversation, which is also why it is safe for one to sit there until it dispatches.
        assertFalse(payload.contains("puppy"), "no body in the outbox: $payload")
        assertTrue(payload.contains("\"sequence\""))
        assertTrue(payload.contains(conversation))
    }

    @Test
    fun `only a new message wakes a phone, not a reaction and not a read`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "seven")
        val afterSend = wakeUpsFor(conversation).size

        client.post("/v1/conversations/$conversation/messages/$clientId/reactions") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), "👍")))
        }
        client.post("/v1/conversations/$conversation/read") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MarkReadRequest.serializer(), MarkReadRequest(UUID.randomUUID().toString(), clientId, true)))
        }

        // Both reach a connected device over realtime and a disconnected one on its next sync.
        // Waking a phone for a thumbs-up is how people learn to turn notifications off.
        assertEquals(afterSend, wakeUpsFor(conversation).size, "nothing else woke anybody")
    }

    @Test
    fun `an edit and a reaction still reach a connected phone at once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "seven", clientId)

        val bens = openSocket(ben)
        client.post("/v1/conversations/$conversation/messages/$clientId") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditMessageRequest.serializer(), EditMessageRequest(UUID.randomUUID().toString(), "eight", 0)))
        }
        client.post("/v1/conversations/$conversation/messages/$clientId/reactions") {
            auth(ana); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), "👍")))
        }
        val kinds = generateSequence { bens.outbound.tryReceive().getOrNull() }
            .filterIsInstance<RealtimeServerFrame.Messaging>().map { it.kind }.toList()
        backend.realtime.close(bens)

        assertTrue(kinds.contains("edit"), "an edit arrives: $kinds")
        assertTrue(kinds.contains("reaction"), "and a reaction: $kinds")
    }

    // ---- reconnect and catch-up (docs/adr/0045) ----------------------------------------------------

    @Test
    fun `a phone that missed everything catches up by the cursor, with nothing lost and nothing twice`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val conversation = client.circleConversation(ana, family)

            // Ben is up to date, then goes away. Everything happens while he is gone.
            client.send(ana, conversation, "one")
            val cursor = client.syncOf(ben, conversation).nextCursor!!.toLong()
            val clientIds = (2..6).map { n ->
                val id = UUID.randomUUID().toString()
                client.send(ana, conversation, "line $n", id)
                id
            }

            // He comes back and asks from where he had reached. Realtime is an optimisation; this is
            // the path that has to be complete.
            val caught = client.syncOf(ben, conversation, after = cursor)
            assertEquals(clientIds, caught.messages.map { it.messageId }, "everything he missed, in order")
            assertTrue(caught.messages.map { it.sequence }.zipWithNext().all { (a, b) -> a < b })

            // Asking again from the new cursor returns nothing: a catch-up is not a replay.
            val again = client.syncOf(ben, conversation, after = caught.nextCursor!!.toLong())
            assertTrue(again.messages.isEmpty(), "nothing twice")
            assertFalse(again.hasMore)
        }

    @Test
    fun `a cursor page is bounded, and hasMore says so honestly`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        repeat(5) { client.send(ana, conversation, "line $it") }

        val first = client.syncOf(ben, conversation, limit = 2)
        // The limit bounds *changes*, not messages: a page may be entirely membership rows, since
        // opening the conversation logged one per member. That is the point of a single log — every
        // kind of change shares one budget and one cursor — and a page of two is a page of two.
        assertTrue(first.messages.size <= 2, "bounded: ${first.messages.size}")
        assertTrue(first.hasMore, "there is more, and it says so rather than looking finished")

        var cursor = first.nextCursor!!.toLong()
        val seen = first.messages.map { it.messageId }.toMutableList()
        while (true) {
            val page = client.syncOf(ben, conversation, after = cursor, limit = 2)
            seen += page.messages.map { it.messageId }
            if (!page.hasMore) break
            cursor = page.nextCursor!!.toLong()
        }
        assertEquals(5, seen.size, "paging reached the end")
        assertEquals(seen.distinct().size, seen.size, "without repeating a message")
    }

    @Test
    fun `a device that was never connected starts from its own joining, not from the beginning`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana)
            val conversation = client.circleConversation(ana, family)
            client.send(ana, conversation, "before ben")

            val inv = client.mutate("/v1/circles/$family/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
                .parse(CreateInvitationResponse.serializer())
            client.mutate("/v1/invitations/accept", ben, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
            clock.advance(60)
            client.circleConversation(ben, family)
            client.send(ana, conversation, "after ben")

            // From zero, which is safe because the *server* applies the join-forward boundary: "from
            // the start of your cursor" is not "from the start of the conversation".
            val page = client.syncOf(ben, conversation, after = 0)
            assertEquals(listOf("after ben"), page.messages.map { it.body })
        }

    // ---- deletion and membership --------------------------------------------------------------------

    @Test
    fun `deleting the person who opened a conversation does not empty it for everybody else`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            // Ana opens it; both of them talk in it.
            val conversation = client.circleConversation(ana, family)
            client.send(ben, conversation, "ben's message")

            // The first version of V011 cascaded from `created_by`, so this would have deleted the
            // conversation and every message in it. One person leaving Cirava would have emptied a
            // family's chat.
            backend.db.transaction { tx ->
                tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(ana.accountId))
            }

            val left = backend.db.read { tx ->
                tx.query("SELECT body FROM messages WHERE conversation_id = ?", UUID.fromString(conversation)) { it.getString("body") }
            }
            assertEquals(listOf("ben's message"), left, "Ben's words are Ben's, and they stayed")
            assertNotNull(
                backend.db.read { tx -> ConversationStore.get(tx, UUID.fromString(conversation)) },
                "and the conversation is still there"
            )
        }

    @Test
    fun `deleting an account takes what that person said on the server, and their reactions with it`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val conversation = client.circleConversation(ana, family)
            val hers = UUID.randomUUID().toString()
            client.send(ana, conversation, "ana's message", hers)
            val his = UUID.randomUUID().toString()
            client.send(ben, conversation, "ben's message", his)
            client.post("/v1/conversations/$conversation/messages/$his/reactions") {
                auth(ana); idempotent(); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(UUID.randomUUID().toString(), "👍")))
            }

            backend.db.transaction { tx ->
                tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(ana.accountId))
            }

            // Somebody who deletes their account has asked to be forgotten, and the server's copy is
            // the part Cirava controls. Copies already on other phones are on those phones.
            val bodies = backend.db.read { tx ->
                tx.query("SELECT body FROM messages WHERE conversation_id = ?", UUID.fromString(conversation)) { it.getString("body") }
            }
            assertEquals(listOf("ben's message"), bodies)
            val reactions = backend.db.read { tx ->
                tx.query("SELECT emoji FROM message_reactions", ) { it.getString("emoji") }
            }
            assertTrue(reactions.isEmpty(), "a deleted account makes no statements, including a thumbs-up")
        }

    @Test
    fun `rejoining a circle gets the conversation again, and not the gap`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "while he was here")

        assertEquals(HttpStatusCode.OK, client.mutate<String>("/v1/circles/$family/members/${ben.accountId}/remove", ana).status)
        client.send(ana, conversation, "while he was away")

        // Time has to move before he is taken back, and not only to be realistic: join-forward is a
        // comparison of instants, so a rejoin that happens at the same instant as the original join is
        // not distinguishable from it by any rule built on timestamps (ADR 0027's choice).
        clock.advance(600)
        val inv = client.mutate("/v1/circles/$family/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
            .parse(CreateInvitationResponse.serializer())
        client.mutate("/v1/invitations/accept", ben, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
        clock.advance(60)
        client.circleConversation(ben, family)
        client.send(ana, conversation, "now he is back")

        // A rejoin is a new interval, not a backdated one: it opens the door forwards and does not
        // hand over what was said while he was outside it.
        assertEquals(listOf("now he is back"), client.historyOf(ben, conversation).messages.map { it.body })
        assertEquals(3, client.historyOf(ana, conversation).messages.size, "and Ana still has all of it")
    }

    // ---- retention ------------------------------------------------------------------------------------

    @Test
    fun `messages are not dropped for age, because a conversation is the history people keep`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val conversation = client.circleConversation(ana, family)
            client.send(ana, conversation, "years ago")

            clock.advance(Duration.ofDays(400).seconds)
            backend.messaging.runUpkeep(Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS), Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS))

            val bodies = backend.db.read { tx ->
                tx.query("SELECT body FROM messages WHERE conversation_id = ?", UUID.fromString(conversation)) { it.getString("body") }
            }
            assertEquals(listOf("years ago"), bodies, "a chat that deleted itself would be broken, not private")
        }

    @Test
    fun `the change log is pruned, and a phone behind the window reads history instead`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val conversation = client.circleConversation(ana, family)
            client.send(ana, conversation, "old news")

            clock.advance(Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS + 1).seconds)
            val upkeep = backend.messaging.runUpkeep(
                Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS), Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS)
            )

            assertTrue(upkeep.prunedChanges >= 1, "the bookkeeping went")
            // The message did not, so a device behind the window is slower rather than stranded.
            val remaining = backend.db.read { tx ->
                tx.query("SELECT body FROM messages WHERE conversation_id = ?", UUID.fromString(conversation)) { it.getString("body") }
            }
            assertEquals(listOf("old news"), remaining)
        }

    @Test
    fun `a conversation nobody is in is closed, and dropped once it has been dead long enough`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            client.family(ana, ben)
            val direct = client.post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }
                .parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId
            client.send(ana, direct, "just between us")

            client.delete("/v1/conversations/$direct/membership") { auth(ana); idempotent() }
            client.delete("/v1/conversations/$direct/membership") { auth(ben); idempotent() }

            val closed = backend.messaging.runUpkeep(Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS), Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS))
            assertEquals(1, closed.closed, "nobody is in it, so it is not a conversation any more")
            assertNotNull(
                backend.db.read { tx -> ConversationStore.get(tx, UUID.fromString(direct)) },
                "closed, not deleted: leaving is not a request to take what was said away from the other person"
            )

            clock.advance(Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS + 1).seconds)
            val dropped = backend.messaging.runUpkeep(Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS), Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS))
            assertEquals(1, dropped.droppedConversations)
            assertNull(backend.db.read { tx -> ConversationStore.get(tx, UUID.fromString(direct)) })
        }

    @Test
    fun `a live conversation is never closed by the sweep`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        client.send(ana, conversation, "still going")

        val upkeep = backend.messaging.runUpkeep(Duration.ofDays(MessagingLimits.CHANGE_LOG_DAYS), Duration.ofDays(MessagingLimits.CLOSED_CONVERSATION_DAYS))
        assertEquals(0, upkeep.closed)
        assertEquals(0, upkeep.droppedConversations)
    }

    // ---- privacy (docs/adr/0045) -------------------------------------------------------------------

    @Test
    fun `a message body appears in the authorized read and nowhere else`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val secret = "the spare key is under the third plant pot"
        client.send(ana, conversation, secret)

        // The one place it belongs: a read by somebody entitled to it.
        assertTrue(client.historyOf(ben, conversation).messages.single().body == secret)

        // The outbox: a durable row that may sit in a queue, be retried, be dumped in a diagnostic.
        val outbox = backend.db.read { tx ->
            tx.query("SELECT payload FROM outbox_events") { it.getString("payload") }
        }.joinToString(" ")
        assertFalse(outbox.contains("plant pot"), "no body in the outbox: $outbox")

        // The change log: the spine a catching-up device reads. References only, by construction.
        val changes = backend.db.read { tx ->
            tx.query("SELECT kind, message_id, account_id FROM conversation_changes") { rs ->
                listOfNotNull(rs.getString("kind"), rs.getObject("message_id", UUID::class.java)?.toString()).joinToString(":")
            }
        }.joinToString(" ")
        assertFalse(changes.contains("plant pot"), "no body in the change log")

        // A row's own printed form: what reaches a log line, a metric label or a crash report.
        val printed = backend.db.read { tx -> ConversationStore.history(tx, UUID.fromString(conversation), Instant.EPOCH, null, 10) }
            .joinToString(" ") { it.toString() }
        assertFalse(printed.contains("plant pot"), "no body in a printed row: $printed")
    }

    @Test
    fun `a realtime frame and a push wake-up both say what changed and not what it says`() =
        TestInfra.app(backend) {
            val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
            val family = client.family(ana, ben)
            val conversation = client.circleConversation(ana, family)

            val bens = openSocket(ben)
            client.send(ana, conversation, "meet me at the usual place")
            val frames = generateSequence { bens.outbound.tryReceive().getOrNull() }.toList()
            backend.realtime.close(bens)

            val text = frames.joinToString(" ") { it.toString() }
            assertFalse(text.contains("usual place"), "no body in a frame: $text")
            // And the wake-up that reaches a phone which is not holding a socket.
            val wakeUps = wakeUpsFor(conversation).joinToString(" ") { it.second }
            assertFalse(wakeUps.contains("usual place"), "no body in a wake-up: $wakeUps")
        }

    @Test
    fun `a read receipt cannot be obtained by asking twice in a different way`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val conversation = client.circleConversation(ana, family)
        val clientId = UUID.randomUUID().toString()
        client.send(ana, conversation, "did you see this?")

        // Ben reads it but does not share the fact.
        client.post("/v1/conversations/$conversation/read") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(MarkReadRequest.serializer(), MarkReadRequest(UUID.randomUUID().toString(), clientId, share = false)))
        }

        // Neither the conversation read nor the change feed may disclose it. Two ways of asking, one
        // answer: "not read" and "not telling" are indistinguishable from outside, on purpose.
        val conversationRead = client.get("/v1/conversations/$conversation") { auth(ana) }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer())
        assertNull(conversationRead.conversation.members.single { it.accountId == ben.accountId }.lastReadMessageId)
        assertTrue(client.syncOf(ana, conversation).reads.isEmpty(), "and no receipt in the change feed either")
    }

    @Test
    fun `a stranger learns nothing from an id they guessed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "stranger")
        client.family(ana, ben)
        val direct = client.post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }
            .parse(com.cirava.backend.api.ConversationResponseBody.serializer()).conversation.conversationId

        // Absent, not forbidden. A 403 on a direct conversation's id would confirm that those two
        // people have one, which is a disclosure about both of them.
        for (path in listOf("", "/messages", "/sync?after=0")) {
            val r = client.get("/v1/conversations/$direct$path") { auth(stranger) }
            assertEquals(HttpStatusCode.NotFound, r.status, "GET $path leaked a 403: ${r.bodyAsText()}")
        }
        assertEquals(HttpStatusCode.NotFound, client.send(stranger, direct, "hello?").status)
    }

    @Test
    fun `sending faster than a person could is refused rather than absorbed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val conversation = client.circleConversation(ana, client.family(ana))

        // The limit is reasoned from ordinary use: a busy family thread is a few messages a minute.
        // 300 in ten minutes leaves room for a real conversation and none for a loop.
        var refused = false
        repeat(320) {
            if (client.send(ana, conversation, "line $it").status == HttpStatusCode.TooManyRequests) {
                refused = true
                return@repeat
            }
        }
        assertTrue(refused, "a send loop is eventually told no")
    }
}
