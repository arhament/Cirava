package com.cirava.backend.trust

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportReceipt
import com.cirava.contract.v1.ReportStatuses
import com.cirava.contract.v1.ReportTargets
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SubmitReportRequest
import com.cirava.contract.v1.TrustReasons
import com.cirava.contract.v1.UpdateProfileRequest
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
import java.util.UUID

/**
 * Reporting (2026-11-29): only what the reporter can see can be reported; the evidence is a copy that outlives the
 * message; a retry or a second report of the same open thing is the same report; nothing about a report reaches the
 * reported person; closed reports go after 180 days; and reports cannot be used as a flood.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportFlowTest {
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
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-rep-$name-1", name)).session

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

    private suspend fun HttpClient.direct(from: SessionGrant, to: SessionGrant): String {
        val r = post("/v1/conversations/direct/${to.accountId}") { auth(from); idempotent() }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(ConversationResponseBody.serializer()).conversation.conversationId
    }

    private suspend fun HttpClient.send(from: SessionGrant, conversation: String, body: String): String {
        val clientId = UUID.randomUUID().toString()
        val r = post("/v1/conversations/$conversation/messages") {
            auth(from); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(clientId, UUID.randomUUID().toString(), body, clock.instant())))
        }
        assertTrue(r.status.value in 200..299, r.bodyAsText())
        return clientId
    }

    private suspend fun HttpClient.report(
        by: SessionGrant,
        target: String,
        account: String? = null,
        conversation: String? = null,
        message: String? = null,
        reason: String = ReportReasons.HARASSMENT,
        details: String? = null,
        clientId: String = UUID.randomUUID().toString()
    ): HttpResponse = post("/v1/reports") {
        auth(by); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(clientId, target, account, conversation, message, reason, details)))
    }

    private fun evidenceOf(reportId: String): Pair<String?, Int?> = runBlocking {
        backend.db.read { tx ->
            tx.queryOne("SELECT evidence_text, octet_length(evidence_photo) AS n FROM reports WHERE id = ?::uuid", reportId) {
                it.getString("evidence_text") to (it.getObject("n") as Number?)?.toInt()
            }!!
        }
    }

    private fun pngPhoto(): ByteArray {
        val img = java.awt.image.BufferedImage(120, 120, java.awt.image.BufferedImage.TYPE_INT_RGB)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Test
    fun `a message is reported with a copy of what it said, and the copy outlives the message`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val threat = client.send(ben, chat, "you will regret this")

        val r = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = threat, reason = ReportReasons.THREATS, details = "  He keeps writing like this.  ")
        assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        val receipt = r.parse(ReportReceipt.serializer())
        assertEquals(ReportStatuses.SUBMITTED, receipt.status)
        assertEquals("you will regret this", evidenceOf(receipt.reportId).first)
        val stored = backend.db.read { tx ->
            tx.queryOne("SELECT subject_id, details, reason FROM reports WHERE id = ?::uuid", receipt.reportId) {
                Triple(it.getObject("subject_id").toString(), it.getString("details"), it.getString("reason"))
            }!!
        }
        assertEquals(Triple(ben.accountId, "He keeps writing like this.", ReportReasons.THREATS), stored)

        // Ben deletes it for everyone: the report still has what it said.
        assertTrue(client.delete("/v1/conversations/$chat/messages/$threat") { auth(ben); idempotent() }.status.value in 200..299)
        assertEquals("you will regret this", evidenceOf(receipt.reportId).first)
    }

    @Test
    fun `only what the reporter can see can be reported, and nothing about one's own`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val hello = client.send(ben, chat, "hello")
        val mine = client.send(ana, chat, "hi")

        // Cy shares nothing with them: neither the message nor the people exist for Cy.
        assertEquals(HttpStatusCode.NotFound, client.report(cy, ReportTargets.MESSAGE, conversation = chat, message = hello).status)
        assertEquals(HttpStatusCode.NotFound, client.report(cy, ReportTargets.PERSON, account = ben.accountId).status)
        assertEquals(HttpStatusCode.NotFound, client.report(ana, ReportTargets.PERSON, account = UUID.randomUUID().toString()).status)
        assertEquals(HttpStatusCode.NotFound, client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = UUID.randomUUID().toString()).status)
        // A photo or a name that does not exist is not reportable either.
        assertEquals(HttpStatusCode.NotFound, client.report(ana, ReportTargets.PROFILE_PHOTO, account = ben.accountId).status)
        assertEquals(HttpStatusCode.NotFound, client.report(ana, ReportTargets.DISPLAY_NAME, account = ben.accountId).status)

        val own = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = mine)
        assertEquals(HttpStatusCode.BadRequest, own.status)
        assertTrue(own.bodyAsText().contains(TrustReasons.REPORT_INVALID))
        assertEquals(HttpStatusCode.BadRequest, client.report(ana, ReportTargets.PERSON, account = ana.accountId).status)
        assertEquals(HttpStatusCode.BadRequest, client.report(ana, ReportTargets.PERSON, account = ben.accountId, reason = "Annoying").status)
        assertEquals(HttpStatusCode.BadRequest, client.report(ana, "Circle", account = ben.accountId).status)
        assertEquals(HttpStatusCode.BadRequest, client.report(ana, ReportTargets.PERSON, account = ben.accountId, details = "x".repeat(1001)).status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/reports") { contentType(ContentType.Application.Json); setBody("{}") }.status)
        assertEquals(0L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM reports") { it.getLong(1) } })
    }

    @Test
    fun `a name and a photo are reported with copies, and the photo copy stays when it is changed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest("Rude Name"))) }
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile/photo") { auth(ben); contentType(ContentType.Image.PNG); setBody(pngPhoto()) }.status)

        val name = client.report(ana, ReportTargets.DISPLAY_NAME, account = ben.accountId, reason = ReportReasons.ABUSIVE_CONTENT).parse(ReportReceipt.serializer())
        assertEquals("Rude Name", evidenceOf(name.reportId).first)
        val photo = client.report(ana, ReportTargets.PROFILE_PHOTO, account = ben.accountId, reason = ReportReasons.INAPPROPRIATE_PHOTO).parse(ReportReceipt.serializer())
        val size = evidenceOf(photo.reportId).second
        assertNotNull(size); assertTrue(size!! > 100)
        client.delete("/v1/account/profile/photo") { auth(ben) }
        assertEquals(size, evidenceOf(photo.reportId).second, "removing the photo does not remove the evidence")
    }

    @Test
    fun `a retry and a second report of the same open thing are the same report`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val id = UUID.randomUUID().toString()
        val first = client.report(ana, ReportTargets.PERSON, account = ben.accountId, clientId = id).parse(ReportReceipt.serializer())
        val retry = client.report(ana, ReportTargets.PERSON, account = ben.accountId, clientId = id)
        assertEquals(HttpStatusCode.OK, retry.status)
        assertEquals(first.reportId, retry.parse(ReportReceipt.serializer()).reportId)
        val again = client.report(ana, ReportTargets.PERSON, account = ben.accountId, reason = ReportReasons.SPAM).parse(ReportReceipt.serializer())
        assertEquals(first.reportId, again.reportId)
        assertTrue(again.alreadyReceived)
        assertEquals(1L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM reports") { it.getLong(1) } })
    }

    @Test
    fun `the reported person never learns of it, and the reporter's export has only their own words`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val m = client.send(ben, chat, "secret words")
        val report = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = m, details = "please look").parse(ReportReceipt.serializer())

        val bensExport = client.get("/v1/account/export") { auth(ben) }.bodyAsText()
        // Nothing of the report reaches Ben: not its id, not the reporter's words, not a reports section about him.
        assertFalse(bensExport.contains(report.reportId))
        assertFalse(bensExport.contains("please look"))
        val anasExport = client.get("/v1/account/export") { auth(ana) }.bodyAsText()
        assertTrue(anasExport.contains("please look"))
        assertTrue(anasExport.contains("reportsYouMade"))
    }

    @Test
    fun `reports cannot be used as a flood`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val messages = (1..21).map { client.send(ben, chat, "message $it") }
        messages.take(20).forEach { assertEquals(HttpStatusCode.Created, client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = it).status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = messages[20]).status)
    }

    @Test
    fun `closed reports and their evidence go after 180 days, open ones stay`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val a = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = client.send(ben, chat, "one")).parse(ReportReceipt.serializer())
        val b = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = client.send(ben, chat, "two")).parse(ReportReceipt.serializer())
        backend.db.transaction { tx ->
            tx.execute("UPDATE reports SET status = 'Dismissed', closed_at = ? WHERE id = ?::uuid", clock.instant(), a.reportId)
        }
        clock.advance(181 * 86_400)
        assertEquals(1, backend.reports.runUpkeep())
        val left = backend.db.read { tx -> tx.query("SELECT id::text FROM reports") { it.getString(1) } }
        assertEquals(listOf(b.reportId), left)
    }

    @Test
    fun `a deleted account leaves the report and its evidence, without its id`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.family(ana, ben)
        val chat = client.direct(ana, ben)
        val r = client.report(ana, ReportTargets.MESSAGE, conversation = chat, message = client.send(ben, chat, "threat")).parse(ReportReceipt.serializer())
        backend.db.transaction { tx -> com.cirava.backend.accounts.AccountRepository.delete(tx, UUID.fromString(ben.accountId)) }
        val row = backend.db.read { tx ->
            tx.queryOne("SELECT subject_id, evidence_text FROM reports WHERE id = ?::uuid", r.reportId) { it.getObject("subject_id") to it.getString("evidence_text") }!!
        }
        assertNull(row.first)
        assertEquals("threat", row.second)
    }

    @Suppress("unused") private val window = Duration.ofDays(180)
}
