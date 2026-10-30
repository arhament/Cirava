package com.cirava.backend.calls

import com.cirava.backend.Backend
import com.cirava.backend.events.OutboxEvent
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AnswerCallRequest
import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.CallEvents
import com.cirava.contract.v1.CallLimits
import com.cirava.contract.v1.CallMedia
import com.cirava.contract.v1.CallReasons
import com.cirava.contract.v1.CallResponse
import com.cirava.contract.v1.CallStates
import com.cirava.contract.v1.CallsResponse
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.EndCallRequest
import com.cirava.contract.v1.IceServersResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.PushKeys
import com.cirava.contract.v1.RealtimeClientFrame
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartCallRequest
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Calls end to end (docs/adr/0050), over HTTP and the realtime socket.
 *
 * What is checked is what the feature promises: a call rings only the other person in the
 * conversation, each description reaches only the participant it is for and is gone when the call
 * ends, nothing about a call carries a description through a frame, a push or the outbox, every
 * ending has its cause, and a ring nobody answers or a call both phones went quiet on cannot stay
 * "in progress".
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CallFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val frames = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }

    private val offer = "v=0\r\no=- 1 2 IN IP4 192.168.18.142\r\ns=-\r\nt=0 0\r\na=candidate:1 1 udp 2122260223 192.168.18.142 40000 typ host\r\n"
    private val answer = "v=0\r\no=- 3 4 IN IP4 192.168.18.50\r\ns=-\r\nt=0 0\r\na=candidate:1 1 udp 2122260223 192.168.18.50 50000 typ host\r\n"

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-call-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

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

    private suspend fun HttpClient.direct(from: SessionGrant, to: SessionGrant): String =
        post("/v1/conversations/direct/${to.accountId}") { auth(from); header("Idempotency-Key", UUID.randomUUID().toString()) }
            .parse(ConversationResponseBody.serializer()).conversation.conversationId

    private suspend fun HttpClient.start(grant: SessionGrant, conversation: String, sdp: String = offer, id: String = UUID.randomUUID().toString()): HttpResponse =
        post("/v1/calls") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(StartCallRequest.serializer(), StartCallRequest(id, conversation, CallMedia.AUDIO, sdp)))
        }

    private suspend fun HttpClient.answerCall(grant: SessionGrant, id: String): HttpResponse =
        post("/v1/calls/$id/answer") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(AnswerCallRequest.serializer(), AnswerCallRequest(answer))) }

    private suspend fun HttpClient.end(grant: SessionGrant, id: String, reason: String = "hangup"): HttpResponse =
        post("/v1/calls/$id/end") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(EndCallRequest.serializer(), EndCallRequest(reason))) }

    private suspend fun HttpClient.view(grant: SessionGrant, id: String): CallDto {
        val r = get("/v1/calls/$id") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(CallResponse.serializer()).call
    }

    private suspend fun DefaultClientWebSocketSession.next(millis: Long = 3_000): RealtimeServerFrame? =
        withTimeoutOrNull(millis) { (incoming.receive() as Frame.Text).readText() }?.let { frames.decodeFromString(RealtimeServerFrame.serializer(), it) }

    private suspend fun HttpClient.open(grant: SessionGrant): DefaultClientWebSocketSession {
        val session = webSocketSession("/v1/realtime")
        session.send(Frame.Text(frames.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Auth(grant.accessToken))))
        assertTrue(session.next() is RealtimeServerFrame.Ready)
        return session
    }

    private suspend fun storedDescriptions(id: String): Pair<String?, String?> = backend.db.read { tx ->
        tx.queryOne("SELECT offer_sdp, answer_sdp FROM calls WHERE id = ?", UUID.fromString(id)) { it.getString(1) to it.getString(2) }!!
    }

    private suspend fun callOutbox(): List<OutboxEvent> = backend.db.read { tx ->
        tx.query("SELECT id, aggregate_type, aggregate_id, event_type, payload::text AS payload FROM outbox_events WHERE aggregate_type = 'Call' ORDER BY created_at, event_type") { rs ->
            OutboxEvent(
                rs.getObject("id", UUID::class.java), rs.getString("aggregate_type"), rs.getString("aggregate_id"), rs.getString("event_type"),
                rs.getString("payload"), clock.instant(), clock.instant(), 0, OutboxEvent.Status.pending, null, null
            )
        }
    }

    // ---- a call, start to finish ---------------------------------------------------------------------

    @Test
    fun `a call rings only the other person, each description reaches only its reader, and none survives the end`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        client.family(ana, ben, cy)
        val conversation = client.direct(ana, ben)
        val ws = createClient { install(WebSockets) }
        val anaWs = ws.open(ana); val benWs = ws.open(ben); val cyWs = ws.open(cy)

        val started = client.start(ana, conversation)
        assertEquals(HttpStatusCode.Created, started.status, started.bodyAsText())
        val call = started.parse(CallResponse.serializer()).call
        assertEquals(CallStates.RINGING, call.state)
        assertNull(call.offerSdp, "the caller is not sent back their own offer")

        assertEquals(RealtimeServerFrame.Call(call.callId, CallEvents.RINGING), benWs.next())
        assertNull(cyWs.next(300), "nobody outside the call hears it ring")
        assertNull(anaWs.next(300))

        assertEquals(offer, client.view(ben, call.callId).offerSdp, "the callee reads the offer")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/calls/${call.callId}") { auth(cy) }.status, "a stranger cannot even see it exists")

        val answered = client.answerCall(ben, call.callId)
        assertEquals(HttpStatusCode.OK, answered.status, answered.bodyAsText())
        assertEquals(RealtimeServerFrame.Call(call.callId, CallEvents.ANSWERED), anaWs.next())
        val forAna = client.view(ana, call.callId)
        assertEquals(CallStates.ACTIVE, forAna.state)
        assertEquals(answer, forAna.answerSdp, "the caller reads the answer")
        val forBen = client.view(ben, call.callId)
        assertNull(forBen.offerSdp); assertNull(forBen.answerSdp)
        assertEquals(null to answer, storedDescriptions(call.callId), "the offer is gone once it has been answered")

        assertEquals(HttpStatusCode.OK, client.post("/v1/calls/${call.callId}/heartbeat") { auth(ben) }.status)

        assertEquals(HttpStatusCode.OK, client.end(ana, call.callId).status)
        assertEquals(RealtimeServerFrame.Call(call.callId, CallEvents.ENDED), benWs.next())
        val ended = client.view(ben, call.callId)
        assertEquals(CallStates.ENDED, ended.state)
        assertEquals(ana.accountId, ended.endedBy)
        assertEquals(null to null, storedDescriptions(call.callId), "no description survives the end")
        assertEquals(HttpStatusCode.OK, client.end(ben, call.callId).status, "hanging up a call that already ended changes nothing")
        assertEquals(CallStates.ENDED, client.view(ben, call.callId).state)

        // Nothing that travels anywhere else carries a description: the outbox has identifiers only, and
        // its push goes to the callee alone, as a call wake-up.
        val events = callOutbox()
        assertEquals(listOf("Call.ringing"), events.map { it.eventType })
        assertFalse(events.any { it.payload.contains("v=0") || it.payload.contains("192.168") })
        val plan = backend.pushFanOut.plan(events.single())!!
        assertEquals(PushKeys.TARGET_CALL, plan.wakeUp.targetType)
        assertEquals(setOf(UUID.fromString(ben.accountId)), plan.accountIds)

        val history = client.get("/v1/calls") { auth(ben) }.parse(CallsResponse.serializer()).calls
        assertEquals(listOf(call.callId), history.map { it.callId })
        assertTrue(history.all { it.offerSdp == null && it.answerSdp == null })
    }

    // ---- every ending has its cause ------------------------------------------------------------------

    @Test
    fun `a ring nobody answers becomes Missed at forty-five seconds, and can no longer be answered`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val call = client.start(ana, client.direct(ana, ben)).parse(CallResponse.serializer()).call
        clock.advance(CallLimits.RING_SECONDS)
        val late = client.answerCall(ben, call.callId)
        assertEquals(HttpStatusCode.Conflict, late.status)
        assertTrue(late.bodyAsText().contains(CallReasons.NOT_LIVE))
        val missed = client.view(ana, call.callId)
        assertEquals(CallStates.MISSED, missed.state)
        assertEquals(call.createdAt.plusSeconds(CallLimits.RING_SECONDS), missed.endedAt, "dated when it became true")
        assertEquals(null to null, storedDescriptions(call.callId))
        assertEquals(listOf("Call.ended", "Call.ringing"), callOutbox().map { it.eventType }.sorted(), "the callee's phone is told to stop ringing")
    }

    @Test
    fun `the upkeep pass settles a ring nobody touched`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val call = client.start(ana, client.direct(ana, ben)).parse(CallResponse.serializer()).call
        clock.advance(CallLimits.RING_SECONDS + 5)
        assertEquals(1, backend.calls.runUpkeep().settled)
        assertEquals(CallStates.MISSED, backend.db.read { tx -> tx.queryOne("SELECT state FROM calls WHERE id = ?", UUID.fromString(call.callId)) { it.getString(1) } })
    }

    @Test
    fun `before an answer the caller cancels and the callee declines`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val conversation = client.direct(ana, ben)
        val first = client.start(ana, conversation).parse(CallResponse.serializer()).call
        client.end(ana, first.callId)
        assertEquals(CallStates.CANCELLED, client.view(ben, first.callId).state)
        val second = client.start(ana, conversation).parse(CallResponse.serializer()).call
        client.end(ben, second.callId)
        assertEquals(CallStates.DECLINED, client.view(ana, second.callId).state)
        assertEquals(ben.accountId, client.view(ana, second.callId).endedBy)
    }

    @Test
    fun `a call both phones stop confirming is Lost, and a phone that could not connect says so`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val conversation = client.direct(ana, ben)
        val call = client.start(ana, conversation).parse(CallResponse.serializer()).call
        client.answerCall(ben, call.callId)
        clock.advance(CallLimits.HEARTBEAT_SECONDS)
        assertEquals(HttpStatusCode.OK, client.post("/v1/calls/${call.callId}/heartbeat") { auth(ana) }.status)
        clock.advance(CallLimits.LOST_AFTER_SECONDS - 1)
        assertEquals(CallStates.ACTIVE, client.view(ben, call.callId).state, "one heartbeat a minute ago keeps it")
        clock.advance(2)
        val lost = client.view(ben, call.callId)
        assertEquals(CallStates.LOST, lost.state)
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/calls/${call.callId}/heartbeat") { auth(ana) }.status)

        val fresh = signIn(client, "ana"); val freshBen = signIn(client, "ben")
        val again = client.start(fresh, conversation).parse(CallResponse.serializer()).call
        client.answerCall(freshBen, again.callId)
        client.end(fresh, again.callId, "failed")
        assertEquals(CallStates.FAILED, client.view(freshBen, again.callId).state)
    }

    // ---- who may call, and when -----------------------------------------------------------------------

    @Test
    fun `nobody can be rung twice at once, and a retried start is the same call`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        client.family(ana, ben, cy)
        val anaBen = client.direct(ana, ben)
        val cyAna = client.direct(cy, ana)
        val id = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.start(ana, anaBen, id = id).status)
        assertEquals(HttpStatusCode.Created, client.start(ana, anaBen, id = id).status, "the same call, not a second")
        val busy = client.start(cy, cyAna)
        assertEquals(HttpStatusCode.Conflict, busy.status)
        assertTrue(busy.bodyAsText().contains(CallReasons.BUSY))
        assertEquals(1, client.get("/v1/calls") { auth(ana) }.parse(CallsResponse.serializer()).calls.size)
    }

    @Test
    fun `only the two people in a direct conversation can be in its call`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        val anaBen = client.direct(ana, ben)
        assertEquals(HttpStatusCode.NotFound, client.start(cy, anaBen).status, "not hers to call from")
        val circleConversation = client.post("/v1/circles/$circle/conversation") { auth(ana); header("Idempotency-Key", UUID.randomUUID().toString()) }
        assertEquals(HttpStatusCode.OK, circleConversation.status, circleConversation.bodyAsText())
        val circleConversationId = circleConversation.parse(ConversationResponseBody.serializer()).conversation.conversationId
        assertEquals(HttpStatusCode.BadRequest, client.start(ana, circleConversationId).status, "a circle conversation has no one person to call")
        val call = client.start(ana, anaBen).parse(CallResponse.serializer()).call
        assertEquals(HttpStatusCode.Forbidden, client.answerCall(ana, call.callId).status, "the caller cannot answer their own call")
        assertEquals(HttpStatusCode.NotFound, client.answerCall(cy, call.callId).status)
    }

    @Test
    fun `a description must look like one and fit`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val conversation = client.direct(ana, ben)
        assertEquals(HttpStatusCode.BadRequest, client.start(ana, conversation, sdp = "hello").status)
        assertEquals(HttpStatusCode.BadRequest, client.start(ana, conversation, sdp = "v=0" + "x".repeat(CallLimits.MAX_SDP_CHARS)).status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/calls") { contentType(ContentType.Application.Json); setBody("{}") }.status)
    }

    @Test
    fun `history goes after thirty days`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val call = client.start(ana, client.direct(ana, ben)).parse(CallResponse.serializer()).call
        client.end(ana, call.callId)
        clock.advance(CallLimits.HISTORY_DAYS * 86_400 + 60)
        assertEquals(1, backend.calls.runUpkeep().deleted)
    }

    // ---- the network path -----------------------------------------------------------------------------

    @Test
    fun `with no relay configured the phone is told so, and offered nothing`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ice = client.get("/v1/calls/ice-servers") { auth(ana) }.parse(IceServersResponse.serializer())
        assertTrue(ice.servers.isEmpty())
        assertFalse(ice.relayAvailable)
    }

    @Test
    fun `a configured relay gets a one-hour credential per person, in the coturn convention`() {
        val secret = "relay-secret-for-test"
        val service = CallService(backend.db, backend.outboxWriter, clock, backend.messaging, CallService.Ice(listOf("stun:stun.example.org:3478"), listOf("turn:turn.example.org:3478"), secret))
        val person = UUID.randomUUID()
        val servers = service.iceServers(person)
        assertEquals(listOf("stun:stun.example.org:3478"), servers[0].urls)
        val turn = servers[1]
        val (expiry, who) = turn.username!!.split(':')
        assertEquals(clock.instant().plusSeconds(3600).epochSecond, expiry.toLong())
        assertEquals(person.toString(), who)
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA1")) }
        assertEquals(Base64.getEncoder().encodeToString(mac.doFinal(turn.username!!.toByteArray())), turn.credential)
        assertFalse(CallService.Ice(emptyList(), listOf("turn:x"), secret).toString().contains(secret))
    }
}
