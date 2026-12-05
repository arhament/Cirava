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

    @Test
    fun `the stream outlives the access token it opened with, through expiry and refresh, and ends with the session`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val anaWs = wsClient(this).open(ana)
        // The access token the socket authenticated with expires, and the app's own refresh replaces it.
        clock.advance(16 * 60)
        val refreshed = client.post("/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.RefreshRequest.serializer(), com.cirava.contract.v1.RefreshRequest(ana.refreshToken, ana.deviceId)))
        }
        assertEquals(HttpStatusCode.OK, refreshed.status)
        val next = refreshed.parse(com.cirava.contract.v1.RefreshResponse.serializer()).session
        anaWs.sendFrame(RealtimeClientFrame.Ping)
        assertTrue(anaWs.next() is RealtimeServerFrame.Pong, "neither the expiry nor the rotation ends the session (audit I5)")
        assertEquals(1, backend.realtime.connectionCount)

        assertEquals(HttpStatusCode.NoContent, client.post("/v1/auth/logout") { auth(next) }.status)
        anaWs.sendFrame(RealtimeClientFrame.Ping)
        var closing: RealtimeServerFrame? = null
        withTimeout(5_000) { while (closing !is RealtimeServerFrame.Closing) { closing = anaWs.next() ?: break } }
        assertTrue(closing is RealtimeServerFrame.Closing && closing.reason == "SessionEnded", "got $closing")
    }

    /** Everything the stream says until it is quiet, of the one kind asked about. */
    private suspend inline fun <reified F : RealtimeServerFrame> DefaultClientWebSocketSession.heard(): List<F> {
        val all = ArrayList<F>()
        while (true) { val f = next(700) ?: return all; if (f is F) all += f }
    }

    private suspend fun HttpClient.json(path: String, grant: SessionGrant, body: String): HttpResponse =
        post(path) { auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun dispatchAll() {
        val dispatcher = com.cirava.backend.events.OutboxDispatcher(backend.db, backend.pushFanOut, batchSize = 50, maxAttempts = 3, clock = clock)
        while (dispatcher.dispatchOnce() > 0) Unit
    }

    @Test
    fun `an open app hears of a request for help at once, with no push at all, and a stranger never does`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val dee = signIn(client, "dee")
        val circle = client.family(ana, ben)
        dispatchAll()
        val ws = wsClient(this)
        // Nobody registered a push token: this is the connection alone. Ben follows no circle on it either.
        val benWs = ws.open(ben); val deeWs = ws.open(dee)

        val alert = client.json("/v1/circles/$circle/safety/alerts", ana, """{"alertId":"${UUID.randomUUID()}","cause":"HelpRequested","createdAt":"${clock.instant()}"}""")
        assertEquals(HttpStatusCode.Created, alert.status, alert.bodyAsText())
        dispatchAll()

        val heard = benWs.heard<RealtimeServerFrame.WakeUp>()
        assertEquals(listOf(com.cirava.contract.v1.PushKeys.TARGET_SAFETY to circle), heard.map { it.targetType to it.targetId })
        assertTrue(deeWs.heard<RealtimeServerFrame.WakeUp>().isEmpty(), "a stranger hears nothing")
        benWs.close(); deeWs.close()
    }

    @Test
    fun `an emergency contact outside the circle hears of it on their open connection`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val shared = client.family(ana, ben)
        val contact = UUID.randomUUID()
        assertEquals(HttpStatusCode.Created, client.json("/v1/safety/contacts", ana, """{"contactId":"$contact","displayName":"Ben","accountId":"${ben.accountId}"}""").status)
        assertEquals(HttpStatusCode.OK, client.json("/v1/safety/contacts/$contact/verify", ana, "{}").status)
        assertEquals(HttpStatusCode.OK, client.json("/v1/circles/$shared/leave", ben, "{}").status)
        val alone = client.family(ana)
        val alertId = UUID.randomUUID()
        dispatchAll()
        val benWs = wsClient(this).open(ben)

        assertEquals(HttpStatusCode.Created, client.json("/v1/circles/$alone/safety/alerts", ana, """{"alertId":"$alertId","cause":"HelpRequested","createdAt":"${clock.instant()}"}""").status)
        dispatchAll()
        assertEquals(listOf(com.cirava.contract.v1.PushKeys.TARGET_CONTACT_ALERT), benWs.heard<RealtimeServerFrame.WakeUp>().map { it.targetType })

        // And told when it is over: the circle's own event never reaches somebody outside the circle.
        assertEquals(HttpStatusCode.OK, client.json("/v1/safety/alerts/$alertId/resolve", ana, """{"resolution":"ConfirmedOkay"}""").status)
        dispatchAll()
        assertEquals(listOf(com.cirava.contract.v1.PushKeys.TARGET_CONTACT_ALERT to alertId.toString()), benWs.heard<RealtimeServerFrame.WakeUp>().map { it.targetType to it.targetId })
        // Said again, it tells nobody again.
        assertEquals(HttpStatusCode.OK, client.json("/v1/safety/alerts/$alertId/resolve", ana, """{"resolution":"ConfirmedOkay"}""").status)
        dispatchAll()
        assertTrue(benWs.heard<RealtimeServerFrame.WakeUp>().isEmpty())
        benWs.close()
    }

    @Test
    fun `a wake-up that has its own frame, or is announced once, is not repeated over the connection`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben); dispatchAll()
        val benWs = wsClient(this).open(ben)
        val keys = com.cirava.contract.v1.PushKeys
        for (type in listOf(keys.TARGET_CONVERSATION, keys.TARGET_CALL, keys.TARGET_AUTOMATION, keys.TARGET_ANNOUNCEMENT, keys.TARGET_TASK_ASSIGNED)) {
            backend.realtime.publishWakeUp(setOf(UUID.fromString(ben.accountId)), UUID.randomUUID().toString(), type, UUID.randomUUID().toString())
        }
        assertTrue(benWs.heard<RealtimeServerFrame.WakeUp>().isEmpty())
        benWs.close()
    }

    @Test
    fun `whoever wrote a task sees it ticked, and the person ticking it is not told`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        val task = UUID.randomUUID()
        assertEquals(HttpStatusCode.Created, client.json("/v1/circles/$circle/tasks", ana, """{"taskId":"$task","title":"Cake","assignKind":"WholeCircle"}""").status)
        val ws = wsClient(this)
        val anaWs = ws.open(ana); val benWs = ws.open(ben)
        for (w in listOf(anaWs, benWs)) { w.sendFrame(RealtimeClientFrame.Subscribe(circle)); w.expectSubscribed(circle) }

        assertEquals(HttpStatusCode.OK, client.json("/v1/tasks/$task/complete", ben, "{}").status)

        assertEquals(listOf(task.toString()), anaWs.heard<RealtimeServerFrame.Planner>().map { it.id })
        assertTrue(benWs.heard<RealtimeServerFrame.Planner>().isEmpty(), "their own act")
        anaWs.close(); benWs.close()
    }

    @Test
    fun `a host sees an answer arrive, to a circle gathering and to an invite-only one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        val ws = wsClient(this)
        val anaWs = ws.open(ana)
        anaWs.sendFrame(RealtimeClientFrame.Subscribe(circle)); anaWs.expectSubscribed(circle)
        for (visibility in listOf("Circle", "InvitedOnly")) {
            val id = UUID.randomUUID()
            val made = client.json(
                "/v1/circles/$circle/gatherings", ana,
                """{"gatheringId":"$id","title":"Lunch","startsAt":"${clock.instant().plusSeconds(7200)}","endsAt":"${clock.instant().plusSeconds(9000)}","zone":"Asia/Karachi","visibility":"$visibility","invite":["${ben.accountId}"]}"""
            )
            assertEquals(HttpStatusCode.Created, made.status, made.bodyAsText())
            anaWs.heard<RealtimeServerFrame.Planner>()

            val answered = client.json("/v1/gatherings/$id/rsvp", ben, """{"rsvp":"Going","shareArrival":false}""")
            assertEquals(HttpStatusCode.OK, answered.status, answered.bodyAsText())
            assertEquals(listOf(id.toString()), anaWs.heard<RealtimeServerFrame.Planner>().map { it.id }, visibility)
        }
        anaWs.close()
    }

    private suspend fun HttpClient.gathering(host: SessionGrant, circle: String, visibility: String, invite: List<SessionGrant>): String {
        val id = UUID.randomUUID().toString()
        val made = json(
            "/v1/circles/$circle/gatherings", host,
            """{"gatheringId":"$id","title":"Lunch","startsAt":"${clock.instant().plusSeconds(7200)}","endsAt":"${clock.instant().plusSeconds(9000)}","zone":"Asia/Karachi","visibility":"$visibility","invite":[${invite.joinToString(",") { "\"" + it.accountId + "\"" }}]}"""
        )
        assertEquals(HttpStatusCode.Created, made.status, made.bodyAsText())
        return id
    }

    private suspend fun DefaultClientWebSocketSession.follow(circle: String) { sendFrame(RealtimeClientFrame.Subscribe(circle)); expectSubscribed(circle) }

    @Test
    fun `a host sees the owner call off their gathering live, and the owner is not told of their own act`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        // Ben hosts; Ana owns the circle. Only a host edits (the evaluator refuses anybody else), but the owner may call
        // it off -- and that is exactly the change the host must not miss.
        val id = client.gathering(ben, circle, "Circle", emptyList())
        val ws = wsClient(this)
        val benWs = ws.open(ben).also { it.follow(circle) }; val anaWs = ws.open(ana).also { it.follow(circle) }; val cyWs = ws.open(cy).also { it.follow(circle) }
        try {
            assertEquals(HttpStatusCode.Forbidden, client.json("/v1/gatherings/$id", ana, """{"title":"Lunch, later"}""").status, "not the host")
            assertTrue(benWs.heard<RealtimeServerFrame.Planner>().isEmpty(), "a refused edit tells nobody")

            assertEquals(HttpStatusCode.OK, client.delete("/v1/gatherings/$id") { auth(ana); header("Idempotency-Key", UUID.randomUUID().toString()) }.status)
            assertEquals(listOf(com.cirava.contract.v1.PlannerChangeKinds.GATHERING_CANCELLED to id), benWs.heard<RealtimeServerFrame.Planner>().map { it.kind to it.id }, "the host")
            assertEquals(listOf(id), cyWs.heard<RealtimeServerFrame.Planner>().map { it.id }, "the rest of the circle")
            assertTrue(anaWs.heard<RealtimeServerFrame.Planner>().isEmpty(), "not the owner who did it")
        } finally { benWs.close(); anaWs.close(); cyWs.close() }
    }

    @Test
    fun `an invite-only gathering is heard by those invited and its host only, including someone invited later`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val circle = client.family(ana, ben, cy)
        val ws = wsClient(this)
        val anaWs = ws.open(ana).also { it.follow(circle) }; val benWs = ws.open(ben).also { it.follow(circle) }; val cyWs = ws.open(cy).also { it.follow(circle) }
        val id = client.gathering(ana, circle, "InvitedOnly", listOf(ben))
        assertEquals(listOf(id), benWs.heard<RealtimeServerFrame.Planner>().map { it.id })
        assertTrue(cyWs.heard<RealtimeServerFrame.Planner>().isEmpty(), "not invited, not told")
        anaWs.heard<RealtimeServerFrame.Planner>()

        assertEquals(HttpStatusCode.OK, client.json("/v1/gatherings/$id/invite", ana, """{"accounts":["${cy.accountId}"]}""").status)
        assertEquals(listOf(id), cyWs.heard<RealtimeServerFrame.Planner>().map { it.id }, "invited now")
        assertEquals(listOf(id), benWs.heard<RealtimeServerFrame.Planner>().map { it.id }, "the guest list changed for the one already invited")

        assertEquals(HttpStatusCode.OK, client.json("/v1/gatherings/$id/rsvp", cy, """{"rsvp":"Maybe","shareArrival":false}""").status)
        assertEquals(listOf(id), anaWs.heard<RealtimeServerFrame.Planner>().map { it.id }, "the host")
        assertEquals(listOf(id), benWs.heard<RealtimeServerFrame.Planner>().map { it.id }, "the other guest")
        assertTrue(cyWs.heard<RealtimeServerFrame.Planner>().isEmpty(), "their own answer")
        anaWs.close(); benWs.close(); cyWs.close()
    }

    @Test
    fun `a shopping item ticked by one person is seen live by whoever made the list`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        val list = UUID.randomUUID(); val item = UUID.randomUUID()
        assertEquals(HttpStatusCode.Created, client.json("/v1/circles/$circle/shopping", ana, """{"listId":"$list","title":"Groceries"}""").status)
        assertEquals(HttpStatusCode.Created, client.json("/v1/shopping/$list/items", ana, """{"itemId":"$item","name":"Bread"}""").status)
        val ws = wsClient(this)
        val anaWs = ws.open(ana).also { it.follow(circle) }; val benWs = ws.open(ben).also { it.follow(circle) }

        val ticked = client.json("/v1/shopping-items/$item", ben, """{"completed":true}""")
        assertEquals(HttpStatusCode.OK, ticked.status, ticked.bodyAsText())
        assertEquals(listOf(com.cirava.contract.v1.PlannerChangeKinds.SHOPPING_ITEM to item.toString()), anaWs.heard<RealtimeServerFrame.Planner>().map { it.kind to it.id })
        assertTrue(benWs.heard<RealtimeServerFrame.Planner>().isEmpty())
        anaWs.close(); benWs.close()
    }
}
