package com.cirava.backend.trust

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AcceptTermsRequest
import com.cirava.contract.v1.BlockRequest
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportReceipt
import com.cirava.contract.v1.ReportTargets
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SubmitReportRequest
import com.cirava.contract.v1.TermsInfoResponse
import com.cirava.contract.v1.TermsReasons
import com.cirava.contract.v1.TermsStatusResponse
import com.cirava.contract.v1.TermsVersions
import com.cirava.contract.v1.UpdateProfileRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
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
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID

/**
 * Terms of use (docs/legal/terms-of-use.md, approved 29 Nov 2026): acceptance is recorded as a version and a time;
 * with enforcement on, new content waits for it and nothing a person needs to stay safe or manage their data does;
 * with it off (every deployment's default), nothing is refused.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TermsFlowTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val enforced: Backend = TestInfra.backend(clock, email = sink, termsEnforced = true)
    private val relaxed: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val moderation = ModerationService(enforced.db, clock, enforced.sessions, sink, setOf("owner"))

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(enforced.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() { enforced.close(); relaxed.close() }

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-terms-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

    private suspend fun HttpClient.accept(who: SessionGrant, version: String = TermsVersions.CURRENT): HttpResponse =
        post("/v1/account/terms/accept") { auth(who); contentType(ContentType.Application.Json); setBody(json.encodeToString(AcceptTermsRequest.serializer(), AcceptTermsRequest(version))) }

    private suspend fun HttpClient.status(who: SessionGrant) = get("/v1/account/terms") { auth(who) }.parse(TermsStatusResponse.serializer())

    private suspend fun HttpClient.circle(owner: SessionGrant): HttpResponse =
        mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))

    /** Ana (who accepted) makes a circle and invites Ben (who has not). */
    private suspend fun HttpClient.family(ana: SessionGrant, ben: SessionGrant): String {
        assertEquals(HttpStatusCode.OK, accept(ana).status)
        val circle = circle(ana).parse(CircleMutationResponse.serializer()).view.circle.circleId
        val inv = mutate("/v1/circles/$circle/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(ben.accountId))
            .parse(CreateInvitationResponse.serializer())
        assertEquals(HttpStatusCode.OK, mutate("/v1/invitations/accept", ben, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status, "joining a circle is not content")
        return circle
    }

    private suspend fun HttpClient.send(from: SessionGrant, conversation: String, body: String, id: String = UUID.randomUUID().toString()): HttpResponse =
        post("/v1/conversations/$conversation/messages") {
            auth(from); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(id, UUID.randomUUID().toString(), body, clock.instant())))
        }

    private suspend fun HttpResponse.assertTermsRefused(what: String) {
        assertEquals(HttpStatusCode.Forbidden, status, "$what: ${bodyAsText()}")
        assertEquals(TermsReasons.TERMS_NOT_ACCEPTED, errorReason(), what)
    }

    @Test
    fun `the current terms are public and a person's own status starts unaccepted`() = TestInfra.app(enforced) {
        val info = client.get("/v1/terms").parse(TermsInfoResponse.serializer())
        assertEquals(TermsVersions.CURRENT, info.currentVersion)
        assertTrue(info.url.endsWith("/terms"))
        val ana = signIn(client, "ana")
        val s = client.status(ana)
        assertEquals(TermsVersions.CURRENT, s.currentVersion)
        assertNull(s.acceptedVersion); assertNull(s.acceptedAt)
        assertFalse(s.upToDate); assertTrue(s.required)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account/terms").status)
    }

    @Test
    fun `accepting records the version and the time once, and an unknown version is refused`() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana")
        val wrong = client.accept(ana, "2020-01-01")
        assertEquals(HttpStatusCode.Conflict, wrong.status)
        assertEquals(TermsReasons.TERMS_VERSION_UNKNOWN, wrong.errorReason())
        val first = client.accept(ana).parse(TermsStatusResponse.serializer())
        assertTrue(first.upToDate); assertFalse(first.required)
        assertEquals(TermsVersions.CURRENT, first.acceptedVersion)
        assertEquals(clock.instant().toString(), first.acceptedAt)
        clock.advance(300)
        val again = client.accept(ana).parse(TermsStatusResponse.serializer())
        assertEquals(first.acceptedAt, again.acceptedAt, "the first acceptance is kept")
        val rows = enforced.db.read { tx -> tx.query("SELECT version FROM terms_acceptances WHERE account_id = ?::uuid", ana.accountId) { it.getString(1) } }
        assertEquals(listOf(TermsVersions.CURRENT), rows)
        val audits = enforced.db.read { tx -> tx.query("SELECT method FROM audit_events WHERE account_id = ?::uuid AND kind = 'TermsAccepted'", ana.accountId) { it.getString(1) } }
        assertEquals(listOf(TermsVersions.CURRENT), audits, "audited once, with the version and nothing about the phone")
        val export = json.parseToJsonElement(client.get("/v1/account/export") { auth(ana) }.bodyAsText()).jsonObject["sections"]!!.jsonObject
        val accepted = export["termsAccepted"]!!.jsonArray
        assertEquals(1, accepted.size, "the acceptance is in the person's own export")
        assertEquals(TermsVersions.CURRENT, accepted[0].jsonObject["version"]!!.jsonPrimitive.content)
    }

    @Test
    fun `with enforcement on, new content waits for acceptance`() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.circle(ben).assertTermsRefused("creating a circle")
        val circle = client.family(ana, ben)
        val chat = client.post("/v1/conversations/direct/${ana.accountId}") { auth(ben); idempotent() }
        assertTrue(chat.status.isSuccess(), "opening a conversation posts nothing: ${chat.status}")
        val conversation = chat.parse(ConversationResponseBody.serializer()).conversation.conversationId
        client.send(ben, conversation, "hello").assertTermsRefused("a message")
        client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest("Ben"))) }
            .assertTermsRefused("a display name")
        client.put("/v1/account/profile/photo") { auth(ben); setBody(ByteArray(64)) }.assertTermsRefused("a photo")
        client.mutate("/v1/circles/$circle/rename", ben, com.cirava.contract.v1.RenameCircleRequest.serializer(), com.cirava.contract.v1.RenameCircleRequest("Ours"))
            .assertTermsRefused("renaming a circle")
        client.post("/v1/circles/$circle/tasks") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateTaskRequest.serializer(), CreateTaskRequest(UUID.randomUUID().toString(), "Milk"))) }
            .assertTermsRefused("a task")
        // Clearing a name is always allowed.
        val cleared = client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest(null))) }
        assertEquals(HttpStatusCode.OK, cleared.status)

        assertEquals(HttpStatusCode.OK, client.accept(ben).status)
        assertEquals(HttpStatusCode.Created, client.send(ben, conversation, "hello").status)
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest("Ben"))) }.status)
        assertEquals(HttpStatusCode.Created, client.circle(ben).status)
    }

    @Test
    fun `safety, location, reports, blocks, reading and the data export never wait for the terms`() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        val conversation = client.post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }.parse(ConversationResponseBody.serializer()).conversation.conversationId
        val m = UUID.randomUUID().toString()
        assertEquals(HttpStatusCode.Created, client.send(ana, conversation, "are you ok?", m).status)

        val grant = client.post("/v1/circles/$circle/location-grants") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(ana.accountId, null))) }
        assertTrue(grant.status.isSuccess(), "sharing location: ${grant.status} ${grant.bodyAsText()}")
        val alert = client.post("/v1/circles/$circle/safety/alerts") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody("""{"alertId":"${UUID.randomUUID()}","cause":"HelpRequested","createdAt":"${clock.instant()}"}""")
        }
        assertEquals(HttpStatusCode.Created, alert.status, "asking for help")
        assertEquals(HttpStatusCode.OK, client.get("/v1/conversations/$conversation/messages") { auth(ben) }.status, "reading")
        val report = client.post("/v1/reports") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.MESSAGE, null, conversation, m, ReportReasons.HARASSMENT)))
        }
        assertEquals(HttpStatusCode.Created, report.status, "reporting")
        val block = client.post("/v1/blocks") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(BlockRequest.serializer(), BlockRequest(ana.accountId))) }
        assertTrue(block.status.isSuccess(), "blocking: ${block.status}")
        assertEquals(HttpStatusCode.OK, client.get("/v1/account/export") { auth(ben) }.status, "the data export")
        assertFalse(client.status(ben).upToDate)
    }

    @Test
    fun `with enforcement off nothing is refused, and the app is still told the terms are not accepted`() = TestInfra.app(relaxed) {
        val ana = signIn(client, "ana")
        assertEquals(HttpStatusCode.Created, client.circle(ana).status)
        val s = client.status(ana)
        assertFalse(s.upToDate); assertFalse(s.required)
    }

    @Test
    fun `a moderator can read a reporter's email for an open report, with a reason, and it is recorded`() = TestInfra.app(enforced) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val circle = client.family(ana, ben)
        assertEquals(HttpStatusCode.OK, client.accept(ben).status)
        val conversation = client.post("/v1/conversations/direct/${ana.accountId}") { auth(ben); idempotent() }.parse(ConversationResponseBody.serializer()).conversation.conversationId
        val m = UUID.randomUUID().toString()
        client.send(ben, conversation, "I will hurt you", m)
        val id = client.post("/v1/reports") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.MESSAGE, null, conversation, m, ReportReasons.THREATS)))
        }.parse(ReportReceipt.serializer()).reportId
        assertTrue(circle.isNotEmpty())

        assertTrue(moderation.reporterContact("intruder", UUID.fromString(id), "danger") is ModerationService.ContactOutcome.Refused)
        assertTrue(moderation.reporterContact("owner", UUID.fromString(id), "  ") is ModerationService.ContactOutcome.Refused, "a reason is required")
        val out = ByteArrayOutputStream()
        assertEquals(0, ModerateCommand.run(moderation, "owner", listOf("contact", id, "Threat of violence; sending emergency information"), PrintStream(out)))
        assertTrue(out.toString().contains("ana@example.com"))
        val rows = enforced.db.read { tx -> tx.query("SELECT action, account_id::text, moderator FROM moderation_actions WHERE report_id = ?::uuid", id) { Triple(it.getString(1), it.getString(2), it.getString(3)) } }
        assertEquals(listOf(Triple("ContactViewed", ana.accountId, "owner")), rows)
        assertFalse(client.get("/v1/account/export") { auth(ana) }.bodyAsText().contains("ContactViewed"), "not part of anyone's export")
        assertFalse(client.get("/v1/account/export") { auth(ben) }.bodyAsText().contains("ContactViewed"))

        moderation.decide("owner", UUID.fromString(id), ModerationService.Decision.Dismiss, "Handled")
        assertTrue(moderation.reporterContact("owner", UUID.fromString(id), "again") is ModerationService.ContactOutcome.Refused, "only while the report is open")
    }
}
