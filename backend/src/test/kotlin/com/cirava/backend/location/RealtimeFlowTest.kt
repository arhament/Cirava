package com.cirava.backend.location

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.LocationGrantDto
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.RealtimeClientFrame
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * The realtime stream over a real WebSocket (docs/adr/0039): the token in the first
 * frame, subscriptions only to circles the caller may view, a publish reaching
 * exactly the entitled viewers, a revocation arriving as a visibility frame and
 * silencing the stream, a session's end closing the connection, and a second
 * connection from the same session replacing the first.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RealtimeFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val frames = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) { auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}") }

    private suspend fun signIn(client: HttpClient, name: String) = IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-test-$name-1", name)).session

    private suspend fun HttpClient.family(ana: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", ana, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent")).parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId)).parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    private suspend fun HttpClient.share(granter: SessionGrant, circle: String, recipient: SessionGrant): LocationGrantDto =
        post("/v1/circles/$circle/location-grants") { auth(granter); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(recipient.accountId))) }.parse(LocationGrantDto.serializer())

    private suspend fun HttpClient.publish(grant: SessionGrant, seq: Long, at: Instant): HttpStatusCode =
        post("/v1/location/publish") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(PublishLocationRequest.serializer(), PublishLocationRequest(listOf(LocationPointDto(seq, 31.5, 74.3, at, 10f, "Gnss", "Precise", false))))) }.status

    private suspend fun DefaultClientWebSocketSession.sendFrame(f: RealtimeClientFrame) = send(Frame.Text(frames.encodeToString(RealtimeClientFrame.serializer(), f)))

    private suspend fun DefaultClientWebSocketSession.next(millis: Long = 5_000): RealtimeServerFrame? =
        try { withTimeoutOrNull(millis) { (incoming.receive() as Frame.Text).readText() }?.let { frames.decodeFromString(RealtimeServerFrame.serializer(), it) } }
        catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) { null }

    private suspend fun DefaultClientWebSocketSession.expectSubscribed(circle: String) {
        val f = next(); assertTrue(f is RealtimeServerFrame.Subscribed && f.circleId == circle, "expected subscribed, got $f")
    }

    private fun wsClient(app: io.ktor.server.testing.ApplicationTestBuilder) = app.createClient { install(WebSockets) }

    private suspend fun HttpClient.open(grant: SessionGrant): DefaultClientWebSocketSession {
        val session = webSocketSession("/v1/realtime")
        session.sendFrame(RealtimeClientFrame.Auth(grant.accessToken))
        val ready = session.next(); assertTrue(ready is RealtimeServerFrame.Ready, "expected ready, got $ready")
        return session
    }

    @Test
    fun `a publish reaches the entitled viewer only, and revocation silences the stream`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        val ws = wsClient(this)
        val benWs = ws.open(ben); val cyWs = ws.open(cy)
        benWs.sendFrame(RealtimeClientFrame.Subscribe(circle)); benWs.expectSubscribed(circle)
        cyWs.sendFrame(RealtimeClientFrame.Subscribe(circle)); cyWs.expectSubscribed(circle)

        // Ana publishes before consenting: nobody hears it.
        assertEquals(HttpStatusCode.OK, client.publish(ana, 1, clock.instant()))
        assertNull(benWs.next(500)); assertNull(cyWs.next(500))

        val grant = client.share(ana, circle, ben)
        val granted = benWs.next()
        assertTrue(granted is RealtimeServerFrame.Visibility && granted.subject == ana.accountId && granted.state == "Granted", "got $granted")
        assertNull(cyWs.next(300), "Cy was not granted anything")

        assertEquals(HttpStatusCode.OK, client.publish(ana, 2, clock.instant().plusSeconds(1)))
        val heard = benWs.next()
        assertTrue(heard is RealtimeServerFrame.Location && heard.circleId == circle && heard.member.accountId == ana.accountId && heard.member.deviceSeq == 2L, "got $heard")
        assertNull(cyWs.next(300), "a point never reaches someone without a grant")

        // An older capture is accepted into the sequence but moves nobody: no frame, since the latest row did not change.
        assertEquals(HttpStatusCode.OK, client.publish(ana, 3, clock.instant().minusSeconds(30)))
        val stale = benWs.next(500)
        assertTrue(stale == null || (stale is RealtimeServerFrame.Location && stale.member.deviceSeq == 2L), "an older point must not overtake: $stale")

        assertEquals(HttpStatusCode.OK, client.delete("/v1/location-grants/${grant.grantId}") { auth(ana) }.status)
        val ended = benWs.next()
        assertTrue(ended is RealtimeServerFrame.Visibility && ended.state == "Ended" && ended.subject == ana.accountId, "got $ended")
        assertEquals(HttpStatusCode.OK, client.publish(ana, 4, clock.instant().plusSeconds(2)))
        assertNull(benWs.next(500), "after revocation the stream is silent")
        benWs.close(); cyWs.close()
    }

    @Test
    fun `anonymous, foreign-circle and replaced connections are refused, and a session's end closes the stream`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val stranger = signIn(client, "dee")
        val circle = client.family(ana, ben)
        val ws = wsClient(this)

        val anon = ws.webSocketSession("/v1/realtime")
        anon.sendFrame(RealtimeClientFrame.Subscribe(circle))
        val refused = anon.next(); assertTrue(refused is RealtimeServerFrame.Closing && refused.reason == "Unauthorized", "got $refused")

        val strangerWs = ws.open(stranger)
        strangerWs.sendFrame(RealtimeClientFrame.Subscribe(circle))
        val denied = strangerWs.next(); assertTrue(denied is RealtimeServerFrame.Denied, "got $denied")
        strangerWs.sendFrame(RealtimeClientFrame.Subscribe("not-an-id"))
        assertTrue(strangerWs.next() is RealtimeServerFrame.Denied)
        strangerWs.sendFrame(RealtimeClientFrame.Ping); assertTrue(strangerWs.next() is RealtimeServerFrame.Pong)
        assertEquals(2, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM location_audit WHERE action = 'SubscriptionDenied' AND subject = ?", UUID.fromString(stranger.accountId)) { it.getLong(1) } }, "both refusals are audited, without a coordinate")
        strangerWs.close()

        val first = ws.open(ben)
        val second = ws.open(ben)
        val replaced = first.next(); assertTrue(replaced is RealtimeServerFrame.Closing && replaced.reason == "Replaced", "got $replaced")
        second.sendFrame(RealtimeClientFrame.Subscribe(circle)); second.expectSubscribed(circle)

        // Ben signs out: the next frame he sends finds no session, and the stream closes.
        assertEquals(HttpStatusCode.NoContent, client.post("/v1/auth/logout") { auth(ben) }.status)
        second.sendFrame(RealtimeClientFrame.Ping)
        var closing: RealtimeServerFrame? = null
        withTimeout(5_000) { while (closing !is RealtimeServerFrame.Closing) { closing = second.next() ?: break } }
        assertTrue(closing is RealtimeServerFrame.Closing && closing.reason == "SessionEnded", "got $closing")
        assertEquals(0, backend.realtime.connectionCount)
    }
}
