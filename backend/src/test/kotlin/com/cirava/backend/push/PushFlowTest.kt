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
        assertEquals(mapOf("tok-ana" to false, "tok-ana-tablet" to false, "tok-ben" to true), sender.sent.associate { it.token to it.wakeUp.urgent }, "Ana did it; Ben is the one being told")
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
        assertTrue(sender.sent.all { it.wakeUp.urgent }, "an alert is urgent for everybody it reaches")
        val wakeUp = sender.sent.first().wakeUp
        assertEquals(PushKeys.TARGET_SAFETY, wakeUp.targetType)
        assertEquals(circleId, wakeUp.targetId)
        assertEquals(setOf(PushKeys.EVENT_ID, PushKeys.TARGET_TYPE, PushKeys.TARGET_ID), wakeUp.toData().keys, "identifiers only")
    }

    @Test
    fun `an automation that tells somebody wakes exactly them, and a circle's rule its members`() = TestInfra.app(backend) {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val ben = signIn(client, "push-ben@example.com", "device-ben-00001")
        val cy = signIn(client, "push-cy@example.com", "device-cy-000001")
        for ((grant, token) in listOf(ana to "tok-ana", ben to "tok-ben", cy to "tok-cy")) client.register(grant, token)
        val circleId = client.createCircle(ana)
        val inv = client.mutate("/v1/circles/$circleId/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
            .parse(com.cirava.contract.v1.CreateInvitationResponse.serializer())
        client.mutate("/v1/invitations/accept", ben, com.cirava.contract.v1.InvitationTokenRequest.serializer(), com.cirava.contract.v1.InvitationTokenRequest(inv.token))
        drain(); sender.clear()

        // As BackendAutomationActions writes them. Until 2026-11-24 both were planned for nobody.
        suspend fun fired(rule: UUID, payload: String) = backend.db.transaction { tx -> backend.outboxWriter.append(tx, "Automation", rule.toString(), "AutomationFired", payload) }
        val mine = UUID.randomUUID()
        fired(mine, """{"automationId":"$mine","version":1,"recipients":["${ana.accountId}"]}""")
        assertEquals(1, drain())
        assertEquals(listOf("tok-ana"), sender.tokens())
        assertEquals(PushKeys.TARGET_AUTOMATION, sender.sent.single().wakeUp.targetType)
        assertEquals(mine.toString(), sender.sent.single().wakeUp.targetId)
        sender.clear()

        val shared = UUID.randomUUID()
        fired(shared, """{"automationId":"$shared","version":1,"circleId":"$circleId"}""")
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-ben"), sender.tokens().toSet(), "its members; never Cy")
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

    /** Ana's circle with Ben and Cy as active members; every phone registered and the outbox drained. */
    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.plannerFamily(): Pair<String, List<SessionGrant>> {
        val ana = signIn(client, "push-ana@example.com", "device-ana-00001")
        val ben = signIn(client, "push-ben@example.com", "device-ben-00001")
        val cy = signIn(client, "push-cy@example.com", "device-cy-000001")
        for ((grant, token) in listOf(ana to "tok-ana", ben to "tok-ben", cy to "tok-cy")) client.register(grant, token)
        val circleId = client.createCircle(ana)
        for (other in listOf(ben, cy)) {
            val inv = client.mutate("/v1/circles/$circleId/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(com.cirava.contract.v1.CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, client.mutate("/v1/invitations/accept", other, com.cirava.contract.v1.InvitationTokenRequest.serializer(), com.cirava.contract.v1.InvitationTokenRequest(inv.token)).status)
        }
        drain(); sender.clear()
        return circleId to listOf(ana, ben, cy)
    }

    private fun gathering(id: String, visibility: String = com.cirava.contract.v1.GatheringVisibilities.CIRCLE, invite: List<String> = emptyList()) =
        com.cirava.contract.v1.CreateGatheringRequest(
            gatheringId = id, title = "Dinner", startsAt = clock.instant().plusSeconds(3 * 3_600),
            endsAt = clock.instant().plusSeconds(5 * 3_600), zone = "Europe/London", visibility = visibility, invite = invite
        )

    @Test
    fun `a new gathering wakes everyone it is visible to except its host, once`() = TestInfra.app(backend) {
        val (circleId, people) = plannerFamily()
        val (ana, ben, _) = people
        val id = UUID.randomUUID().toString()

        // Before this, creating a gathering appended nothing to the outbox: only phones with the app
        // open (a live realtime socket) ever heard that something had been planned.
        val created = client.mutate("/v1/circles/$circleId/gatherings", ana, com.cirava.contract.v1.CreateGatheringRequest.serializer(), gathering(id, invite = listOf(ben.accountId)))
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        assertEquals(1, drain())
        assertEquals(setOf("tok-ben", "tok-cy"), sender.tokens().toSet(), "the whole circle can see it; its host is not told about her own plan")
        val wakeUp = sender.sent.first().wakeUp
        assertEquals(PushKeys.TARGET_GATHERING_INVITED, wakeUp.targetType)
        assertEquals(id, wakeUp.targetId)
        assertEquals(setOf(PushKeys.EVENT_ID, PushKeys.TARGET_TYPE, PushKeys.TARGET_ID), wakeUp.toData().keys, "identifiers only: no title, no venue")
        sender.clear()

        // A retried create (the same device id) is the same gathering, and rings nobody again.
        client.mutate("/v1/circles/$circleId/gatherings", ana, com.cirava.contract.v1.CreateGatheringRequest.serializer(), gathering(id, invite = listOf(ben.accountId)))
        assertEquals(0, drain())
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `an invite-only gathering wakes only the people invited, and a later invitation wakes only the newcomer`() = TestInfra.app(backend) {
        val (circleId, people) = plannerFamily()
        val (ana, ben, cy) = people
        val id = UUID.randomUUID().toString()
        val surprise = gathering(id, visibility = com.cirava.contract.v1.GatheringVisibilities.INVITED_ONLY, invite = listOf(ben.accountId))
        assertEquals(HttpStatusCode.Created, client.mutate("/v1/circles/$circleId/gatherings", ana, com.cirava.contract.v1.CreateGatheringRequest.serializer(), surprise).status)
        assertEquals(1, drain())
        assertEquals(listOf("tok-ben"), sender.tokens(), "a surprise is not announced to its guest of honour")
        sender.clear()

        val invited = client.mutate("/v1/gatherings/$id/invite", ana, com.cirava.contract.v1.InviteRequest.serializer(), com.cirava.contract.v1.InviteRequest(listOf(ben.accountId, cy.accountId)))
        assertEquals(HttpStatusCode.OK, invited.status, invited.bodyAsText())
        assertEquals(1, drain())
        assertEquals(listOf("tok-cy"), sender.tokens(), "Ben was already invited; only Cy is new")
        assertEquals(PushKeys.TARGET_GATHERING_INVITED, sender.sent.single().wakeUp.targetType)
    }

    @Test
    fun `an edit and a cancellation wake the others, and a second cancellation wakes nobody`() = TestInfra.app(backend) {
        val (circleId, people) = plannerFamily()
        val (ana, _, _) = people
        val id = UUID.randomUUID().toString()
        client.mutate("/v1/circles/$circleId/gatherings", ana, com.cirava.contract.v1.CreateGatheringRequest.serializer(), gathering(id))
        drain(); sender.clear()

        val edited = client.mutate("/v1/gatherings/$id", ana, com.cirava.contract.v1.UpdateGatheringRequest.serializer(), com.cirava.contract.v1.UpdateGatheringRequest(title = "Dinner at eight"))
        assertEquals(HttpStatusCode.OK, edited.status, edited.bodyAsText())
        assertEquals(1, drain())
        assertEquals(setOf("tok-ben", "tok-cy"), sender.tokens().toSet())
        assertEquals(PushKeys.TARGET_GATHERING_CHANGED, sender.sent.first().wakeUp.targetType)
        sender.clear()

        assertEquals(HttpStatusCode.OK, client.delete("/v1/gatherings/$id") { auth(ana) }.status)
        assertEquals(1, drain())
        assertEquals(setOf("tok-ben", "tok-cy"), sender.tokens().toSet())
        assertEquals(PushKeys.TARGET_GATHERING_CANCELLED, sender.sent.first().wakeUp.targetType)
        sender.clear()

        client.delete("/v1/gatherings/$id") { auth(ana) }
        assertEquals(0, drain(), "called off once is told once")
    }

    @Test
    fun `an announcement wakes the rest of the circle with the circle's id, once`() = TestInfra.app(backend) {
        val (circleId, people) = plannerFamily()
        val (_, ben, _) = people
        val request = com.cirava.contract.v1.CreateAnnouncementRequest(UUID.randomUUID().toString(), "Bins go out tonight")
        val posted = client.mutate("/v1/circles/$circleId/announcements", ben, com.cirava.contract.v1.CreateAnnouncementRequest.serializer(), request)
        assertEquals(HttpStatusCode.Created, posted.status, posted.bodyAsText())
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-cy"), sender.tokens().toSet(), "everyone but the author")
        val wakeUp = sender.sent.first().wakeUp
        assertEquals(PushKeys.TARGET_ANNOUNCEMENT, wakeUp.targetType)
        assertEquals(circleId, wakeUp.targetId)
        sender.clear()

        // The phone's offline queue replaying the same post is the same announcement.
        client.mutate("/v1/circles/$circleId/announcements", ben, com.cirava.contract.v1.CreateAnnouncementRequest.serializer(), request)
        assertEquals(0, drain())
    }

    @Test
    fun `a reminder is pushed to the people coming and the host, and nobody else`() = TestInfra.app(backend) {
        val (circleId, people) = plannerFamily()
        val (ana, ben, cy) = people
        val id = UUID.randomUUID().toString()
        val soon = gathering(id, invite = listOf(ben.accountId, cy.accountId)).copy(
            startsAt = clock.instant().plusSeconds(30 * 60), endsAt = clock.instant().plusSeconds(90 * 60)
        )
        client.mutate("/v1/circles/$circleId/gatherings", ana, com.cirava.contract.v1.CreateGatheringRequest.serializer(), soon)
        client.mutate("/v1/gatherings/$id/rsvp", ben, com.cirava.contract.v1.RespondToGatheringRequest.serializer(), com.cirava.contract.v1.RespondToGatheringRequest("Going"))
        client.mutate("/v1/gatherings/$id/rsvp", cy, com.cirava.contract.v1.RespondToGatheringRequest.serializer(), com.cirava.contract.v1.RespondToGatheringRequest("Declined"))
        drain(); sender.clear()

        assertEquals(1, backend.planner.sendDueReminders().size)
        assertEquals(1, drain())
        assertEquals(setOf("tok-ana", "tok-ben"), sender.tokens().toSet(), "Cy declined; reminding her would only teach her to mute Cirava")
        assertEquals(PushKeys.TARGET_GATHERING_SOON, sender.sent.first().wakeUp.targetType)
        assertEquals(id, sender.sent.first().wakeUp.targetId)
        sender.clear()

        assertTrue(backend.planner.sendDueReminders().isEmpty())
        assertEquals(0, drain(), "a reminder goes out once")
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
