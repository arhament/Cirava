package com.cirava.backend.push

import com.cirava.backend.Backend
import com.cirava.backend.events.OutboxDispatcher
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.PushKeys
import com.cirava.contract.v1.PushPlatforms
import com.cirava.contract.v1.PushTokenRequest
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Push over the real contract (docs/adr/0036): tokens registered per session, every
 * circle event waking exactly the phones it concerns with an identifiers-only
 * wake-up, dead tokens forgotten, an unavailable platform retried by the outbox, and a
 * session's end silencing its phone. The outbox is driven by hand so every assertion
 * follows a known pass, never a timer.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PushFlowTest {
    /** Records every send and answers as scripted. */
    private class ScriptedSender : PushSender {
        data class Sent(val token: String, val wakeUp: PushWakeUp)
        val sent = CopyOnWriteArrayList<Sent>()
        @Volatile var answer: (String) -> PushSendResult = { PushSendResult.Sent }
        override val name = "scripted"
        override suspend fun send(token: String, wakeUp: PushWakeUp): PushSendResult { sent += Sent(token, wakeUp); return answer(token) }
        fun tokens() = sent.map { it.token }
        fun clear() = sent.clear()
    }

    private val clock = MutableClock()
    private val mail = LocalSinkEmailProvider()
    private val sender = ScriptedSender()
    private val backend: Backend = TestInfra.backend(clock, email = mail, pushSender = sender)
    private val dispatcher = OutboxDispatcher(backend.db, backend.pushFanOut, batchSize = 50, maxAttempts = 3, clock = clock)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; mail.clear(); sender.clear(); sender.answer = { PushSendResult.Sent } }

    @AfterAll
    fun close() = backend.close()

    private suspend fun HttpClient.register(grant: SessionGrant, token: String, platform: String = PushPlatforms.FCM): HttpResponse =
        put("/v1/push/token") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(PushTokenRequest.serializer(), PushTokenRequest(platform, token))) }

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>? = null, body: T? = null): HttpResponse =
        post(path) {
            auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json)
            setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
        }

    private suspend fun HttpClient.createCircle(grant: SessionGrant): String {
        val r = mutate("/v1/circles", grant, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
        assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        return r.parse(CircleMutationResponse.serializer()).view.circle.circleId
    }

    /** Drains the outbox: every pending event delivered, then nothing left. */
    private suspend fun drain(): Int { var n = 0; while (true) { val k = dispatcher.dispatchOnce(); if (k == 0) return n; n += k } }

    private suspend fun signIn(client: HttpClient, email: String, device: String) = IdentityClient.signIn(client, mail, email, IdentityClient.device(device, device)).session

    @Test
    fun `a token is registered for the session and validated`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        assertEquals(HttpStatusCode.NoContent, client.register(ana, "tok-ana-1").status)
        assertEquals("tok-ana-1", backend.pushTokens.forSession(UUID.fromString(ana.sessionId))!!.token)
        // The same token again is the same row; a new token replaces it.
        assertEquals(HttpStatusCode.NoContent, client.register(ana, "tok-ana-1").status)
        assertEquals(HttpStatusCode.NoContent, client.register(ana, "tok-ana-2").status)
        assertEquals("tok-ana-2", backend.pushTokens.forSession(UUID.fromString(ana.sessionId))!!.token)
        assertEquals(HttpStatusCode.BadRequest, client.register(ana, "tok", platform = "apns").status)
        assertEquals(HttpStatusCode.BadRequest, client.register(ana, " ").status)
        assertEquals(HttpStatusCode.BadRequest, client.register(ana, "x".repeat(PushTokenStore.MAX_TOKEN_LENGTH + 1)).status)
        assertEquals(HttpStatusCode.Unauthorized, client.put("/v1/push/token") { contentType(ContentType.Application.Json); setBody("""{"platform":"fcm","token":"t"}""") }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/push/token") { auth(ana) }.status)
        assertNull(backend.pushTokens.forSession(UUID.fromString(ana.sessionId)))
    }

    @Test
    fun `a circle event wakes every phone the circle concerns with identifiers only`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val anaTablet = signIn(client, "push-ana@example.com", "device-ana-00002")
        val ben = signIn(client, "push-ben@example.com", "device-ben-00001")
        val cy = signIn(client, "push-cy@example.com", "device-cy-000001")
        for ((grant, token) in listOf(ana to "tok-ana", anaTablet to "tok-ana-tablet", ben to "tok-ben", cy to "tok-cy")) client.register(grant, token)
        drain() // the sign-ins' AccountCreated events, which wake nobody

        val circleId = client.createCircle(ana)
        assertEquals(1, drain())
        // Creation wakes the creator's phones (her tablet must learn it) and nobody else.
        assertEquals(setOf("tok-ana", "tok-ana-tablet"), sender.tokens().toSet())
        val created = sender.sent.first().wakeUp
        assertEquals(PushKeys.TARGET_CIRCLE, created.targetType)
        assertEquals(circleId, created.targetId)
        assertEquals(setOf(PushKeys.EVENT_ID, PushKeys.TARGET_TYPE, PushKeys.TARGET_ID), created.toData().keys)
        assertTrue(UUID.fromString(created.eventId) != null)
        sender.clear()

        // A targeted invitation wakes the recipient too — he is Invited from that moment — and never Cy.
        val invited = client.mutate("/v1/circles/$circleId/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
        assertEquals(HttpStatusCode.Created, invited.status, invited.bodyAsText())
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-ana-tablet", "tok-ben"), sender.tokens().toSet())
        assertEquals(circleId, sender.sent.first().wakeUp.targetId)
        sender.clear()

        // Ben declines: the Invited record goes, yet the decline still wakes him (he is named) and Ana.
        val token = json.parseToJsonElement(invited.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val declined = client.post("/v1/invitations/decline") { auth(ben); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody("""{"token":"$token"}""") }
        assertEquals(HttpStatusCode.NoContent, declined.status, declined.bodyAsText())
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-ana-tablet", "tok-ben"), sender.tokens().toSet(), "the decliner's other phones learn it too")
    }

    @Test
    fun `a request for help wakes the circle's phones, and nobody outside it`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val ben = signIn(client, "push-ben@example.com", "device-ben-00001")
        val cy = signIn(client, "push-cy@example.com", "device-cy-000001")
        for ((grant, token) in listOf(ana to "tok-ana", ben to "tok-ben", cy to "tok-cy")) client.register(grant, token)
        val circleId = client.createCircle(ana)
        val inv = client.mutate("/v1/circles/$circleId/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
            .parse(com.cirava.contract.v1.CreateInvitationResponse.serializer())
        assertEquals(HttpStatusCode.OK, client.mutate("/v1/invitations/accept", ben, com.cirava.contract.v1.InvitationTokenRequest.serializer(), com.cirava.contract.v1.InvitationTokenRequest(inv.token)).status)
        drain(); sender.clear()

        // Before the recovery audit (R6) this event was planned for nobody: the help request was
        // stored and marked Sent, and no phone was ever woken to read it.
        val help = client.mutate(
            "/v1/circles/$circleId/safety/alerts", ana, com.cirava.contract.v1.RaiseSafetyAlertRequest.serializer(),
            com.cirava.contract.v1.RaiseSafetyAlertRequest(UUID.randomUUID().toString(), com.cirava.contract.v1.SafetyAlertCauses.HELP_REQUESTED, createdAt = clock.instant())
        )
        assertEquals(HttpStatusCode.Created, help.status, help.bodyAsText())
        assertEquals(1, drain())

        assertEquals(setOf("tok-ana", "tok-ben"), sender.tokens().toSet(), "her circle, and her own phone; never Cy")
        val wakeUp = sender.sent.first().wakeUp
        assertEquals(PushKeys.TARGET_SAFETY, wakeUp.targetType)
        assertEquals(circleId, wakeUp.targetId)
        assertEquals(setOf(PushKeys.EVENT_ID, PushKeys.TARGET_TYPE, PushKeys.TARGET_ID), wakeUp.toData().keys, "identifiers only")
    }

    @Test
    fun `the person who leaves is woken about it, then never again`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val ben = signIn(client, "push-ben@example.com", "device-ben-00001")
        client.register(ana, "tok-ana"); client.register(ben, "tok-ben")
        val circleId = client.createCircle(ana)
        val invited = client.mutate("/v1/circles/$circleId/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
        val token = json.parseToJsonElement(invited.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val accepted = client.post("/v1/invitations/accept") { auth(ben); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody("""{"token":"$token"}""") }
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        drain(); sender.clear()

        assertEquals(HttpStatusCode.OK, client.mutate<Unit>("/v1/circles/$circleId/leave", ben).status)
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-ben"), sender.tokens().toSet(), "the member who left learns it on every phone")
        sender.clear()

        assertEquals(HttpStatusCode.OK, client.mutate("/v1/circles/$circleId/rename", ana, com.cirava.contract.v1.RenameCircleRequest.serializer(), com.cirava.contract.v1.RenameCircleRequest("Home")).status)
        assertEquals(1, drain())
        assertEquals(listOf("tok-ana"), sender.tokens(), "someone who left is not told what the circle does afterwards")
    }

    @Test
    fun `a dead token is forgotten and an unavailable platform is retried by the outbox`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val anaTablet = signIn(client, "push-ana@example.com", "device-ana-00002")
        client.register(ana, "tok-ana"); client.register(anaTablet, "tok-ana-tablet")
        drain()

        sender.answer = { if (it == "tok-ana-tablet") PushSendResult.DeadToken("UNREGISTERED") else PushSendResult.Sent }
        val circleId = client.createCircle(ana)
        assertEquals(1, drain())
        assertNull(backend.pushTokens.forSession(UUID.fromString(anaTablet.sessionId)), "the platform said the address is gone")
        assertEquals("tok-ana", backend.pushTokens.forSession(UUID.fromString(ana.sessionId))!!.token)
        sender.clear()

        sender.answer = { PushSendResult.Unavailable("UNAVAILABLE") }
        client.mutate("/v1/circles/$circleId/rename", ana, com.cirava.contract.v1.RenameCircleRequest.serializer(), com.cirava.contract.v1.RenameCircleRequest("Home"))
        assertEquals(1, dispatcher.dispatchOnce())
        assertEquals(0, dispatcher.dispatchOnce(), "backed off, not retried immediately")
        clock.advance(5)
        sender.answer = { PushSendResult.Sent }
        assertEquals(1, dispatcher.dispatchOnce())
        assertEquals(listOf("tok-ana", "tok-ana"), sender.tokens(), "the same wake-up went out again once the platform answered")
        assertEquals(1, sender.sent.map { it.wakeUp.eventId }.distinct().size)
    }

    @Test
    fun `a signed-out or revoked session is never woken again`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val anaTablet = signIn(client, "push-ana@example.com", "device-ana-00002")
        val anaLaptop = signIn(client, "push-ana@example.com", "device-ana-00003")
        client.register(ana, "tok-ana"); client.register(anaTablet, "tok-ana-tablet"); client.register(anaLaptop, "tok-ana-laptop")
        drain()

        assertEquals(HttpStatusCode.NoContent, client.post("/v1/auth/logout") { auth(anaTablet) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/sessions/${anaLaptop.sessionId}") { auth(ana) }.status)
        client.createCircle(ana)
        assertEquals(1, drain())
        assertEquals(listOf("tok-ana"), sender.tokens())
        assertNull(backend.pushTokens.forSession(UUID.fromString(anaTablet.sessionId)))
        assertNull(backend.pushTokens.forSession(UUID.fromString(anaLaptop.sessionId)))
    }

    @Test
    fun `a token that moves to a new session leaves its old one`() = TestInfra.app(backend) {
        val first = signIn(client, "push-ana@example.com", "device-ana-00001")
        client.register(first, "tok-same-install")
        val second = signIn(client, "push-ana@example.com", "device-ana-00001")
        client.register(second, "tok-same-install")
        assertNull(backend.pushTokens.forSession(UUID.fromString(first.sessionId)))
        assertEquals("tok-same-install", backend.pushTokens.forSession(UUID.fromString(second.sessionId))!!.token)
    }

    @Test
    fun `an account event wakes nobody and a rejected registration names its reason`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        client.register(ana, "tok-ana")
        // Sign-in appended AccountCreated: not a circle fact, no wake-up.
        assertTrue(drain() >= 1)
        assertTrue(sender.sent.isEmpty())
        val r = client.register(ana, "tok", platform = "sms")
        assertEquals("platform must be fcm", r.errorReason())
    }
}
