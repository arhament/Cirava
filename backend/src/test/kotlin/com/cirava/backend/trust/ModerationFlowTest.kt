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
import com.cirava.contract.v1.ReportReceipt
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportStatuses
import com.cirava.contract.v1.ReportTargets
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SubmitReportRequest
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID

/**
 * Moderation (2026-11-29): only a configured moderator acts; every action is recorded with a reason; actions are
 * reversible where they limit an account; nothing is reachable through the public API; and the reporter is never
 * named to the reported person.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModerationFlowTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val moderation = ModerationService(backend.db, clock, backend.sessions, sink, setOf("owner"))

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private fun HttpRequestBuilder.idempotent() = header("Idempotency-Key", UUID.randomUUID().toString())

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-mod-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); idempotent(); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

    private suspend fun HttpClient.family(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token))
        }
        return circle
    }

    /** Ana reports Ben's message; returns the report id. */
    private suspend fun HttpClient.reported(ana: SessionGrant, ben: SessionGrant): UUID {
        family(ana, ben)
        val chat = post("/v1/conversations/direct/${ben.accountId}") { auth(ana); idempotent() }.parse(ConversationResponseBody.serializer()).conversation.conversationId
        val m = UUID.randomUUID().toString()
        post("/v1/conversations/$chat/messages") {
            auth(ben); idempotent(); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendMessageRequest.serializer(), SendMessageRequest(m, UUID.randomUUID().toString(), "go away or else", clock.instant())))
        }
        val r = post("/v1/reports") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.MESSAGE, null, chat, m, ReportReasons.THREATS, "scared")))
        }
        return UUID.fromString(r.parse(ReportReceipt.serializer()).reportId)
    }

    private fun status(id: UUID): String = runBlocking { backend.db.read { tx -> tx.queryOne("SELECT status FROM reports WHERE id = ?", id) { it.getString(1) }!! } }

    @Test
    fun `only a configured moderator sees or decides anything, and there is no route to it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        assertNull(moderation.queue("someone"))
        assertNull(moderation.show("", id))
        assertTrue(moderation.decide("ben", id, ModerationService.Decision.Suspend, "revenge") is ModerationService.Outcome.Refused)
        assertEquals(ReportStatuses.SUBMITTED, status(id))
        for (path in listOf("/v1/moderation", "/v1/reports", "/v1/reports/$id", "/v1/admin/reports")) {
            val r = client.get(path) { auth(ana) }
            assertTrue(r.status == HttpStatusCode.NotFound || r.status == HttpStatusCode.MethodNotAllowed, "$path answered ${r.status}")
        }
    }

    @Test
    fun `the moderator sees the evidence and both histories, claims, and dismisses with a recorded reason`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        assertEquals(listOf(id), moderation.queue("owner")!!.map { it.id })
        val detail = moderation.show("owner", id)!!
        assertEquals("go away or else", detail.evidenceText)
        assertEquals("scared", detail.details)
        assertEquals(mapOf(ReportStatuses.SUBMITTED to 1), detail.subjectHistory)
        assertEquals(mapOf(ReportStatuses.SUBMITTED to 1), detail.reporterHistory)
        assertEquals(ModerationService.Outcome.Done, moderation.claim("owner", id))
        assertEquals(ReportStatuses.UNDER_REVIEW, status(id))
        assertTrue(moderation.decide("owner", id, ModerationService.Decision.Dismiss, "  ") is ModerationService.Outcome.Refused, "a reason is required")
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", id, ModerationService.Decision.Dismiss, "Not a threat in context"))
        assertEquals(ReportStatuses.DISMISSED, status(id))
        val actions = backend.db.read { tx -> tx.query("SELECT action, moderator, reason FROM moderation_actions WHERE report_id = ? ORDER BY created_at", id) { Triple(it.getString(1), it.getString(2), it.getString(3)) } }
        assertEquals(listOf("Claim", "Dismiss"), actions.map { it.first })
        assertTrue(actions.all { it.second == "owner" })
        assertTrue(moderation.queue("owner")!!.isEmpty())
        assertTrue(moderation.decide("owner", id, ModerationService.Decision.Suspend, "again") is ModerationService.Outcome.Refused, "a closed report is closed")
    }

    @Test
    fun `a warning reaches the person with the reason and never names the reporter`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        sink.clear()
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", id, ModerationService.Decision.Warn, "Threatening messages are not allowed."))
        val mail = sink.messagesFor("ben@example.com").single()
        assertTrue(mail.text.contains("Threatening messages are not allowed."))
        assertFalse(mail.text.contains("ana", ignoreCase = true))
        assertFalse(mail.text.contains(ana.accountId))
        assertTrue(sink.messagesFor("ana@example.com").isEmpty())
        assertEquals(ReportStatuses.ACTIONED, status(id))
    }

    @Test
    fun `a photo and a name can be removed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest("Bad Name"))) }
        val img = java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB)
        client.put("/v1/account/profile/photo") { auth(ben); contentType(ContentType.Image.PNG); setBody(ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()) }
        moderation.decide("owner", id, ModerationService.Decision.RemovePhoto, "Inappropriate photo")
        assertEquals(0L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM profile_photos") { it.getLong(1) }!! })
        val id2 = client.post("/v1/reports") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.DISPLAY_NAME, ben.accountId, null, null, ReportReasons.ABUSIVE_CONTENT)))
        }.parse(ReportReceipt.serializer()).reportId
        moderation.decide("owner", UUID.fromString(id2), ModerationService.Decision.ResetName, "Abusive name")
        assertNull(backend.db.read { tx -> tx.queryOne("SELECT display_name FROM accounts WHERE id = ?::uuid", ben.accountId) { it.getString(1) } })
    }

    @Test
    fun `a restriction stops new contact, a photo and a name for its days, and can be lifted`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cy = signIn(client, "cy")
        val id = client.reported(ana, ben)
        client.family(ben, cy)
        assertTrue(moderation.decide("owner", id, ModerationService.Decision.Restrict, "Cooling off") is ModerationService.Outcome.Refused, "days are required")
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", id, ModerationService.Decision.Restrict, "Cooling off", days = 7))
        assertEquals(HttpStatusCode.Forbidden, client.post("/v1/conversations/direct/${cy.accountId}") { auth(ben); idempotent() }.status)
        assertEquals(HttpStatusCode.BadRequest, client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody("""{"displayName":"New"}""") }.status)
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile") { auth(ben); contentType(ContentType.Application.Json); setBody("""{"displayName":null}""") }.status, "removing a name is always allowed")
        assertEquals(ModerationService.Outcome.Done, moderation.lift("owner", UUID.fromString(ben.accountId), "Appeal accepted"))
        assertEquals(HttpStatusCode.OK, client.post("/v1/conversations/direct/${cy.accountId}") { auth(ben); idempotent() }.status)
        // A restriction also ends by itself.
        val id2 = client.post("/v1/reports") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.PERSON, ben.accountId, null, null, ReportReasons.SPAM)))
        }.parse(ReportReceipt.serializer()).reportId
        moderation.decide("owner", UUID.fromString(id2), ModerationService.Decision.Restrict, "Spam", days = 1)
        clock.advance(2 * 86_400)
        val benLater = signIn(client, "ben") // two days on, his earlier access token has expired
        assertEquals(HttpStatusCode.OK, client.put("/v1/account/profile") { auth(benLater); contentType(ContentType.Application.Json); setBody("""{"displayName":"Ben"}""") }.status)
    }

    @Test
    fun `a suspension ends every session and blocks sign-in, and can be undone`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", id, ModerationService.Decision.Suspend, "Repeated threats"))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/people") { auth(ben) }.status, "his session ended")
        assertEquals("locked", backend.db.read { tx -> tx.queryOne("SELECT state FROM accounts WHERE id = ?::uuid", ben.accountId) { it.getString(1) } })
        assertEquals(ModerationService.Outcome.Done, moderation.lift("owner", UUID.fromString(ben.accountId), "Appeal accepted"))
        assertEquals("active", backend.db.read { tx -> tx.queryOne("SELECT state FROM accounts WHERE id = ?::uuid", ben.accountId) { it.getString(1) } })
        val kinds = backend.db.read { tx -> tx.query("SELECT action FROM moderation_actions WHERE account_id = ?::uuid ORDER BY created_at", ben.accountId) { it.getString(1) } }
        assertEquals(listOf("Suspend", "Unsuspend"), kinds)
    }

    @Test
    fun `the command prints the queue for a moderator and refuses anyone else`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        val out = ByteArrayOutputStream()
        assertEquals(0, ModerateCommand.run(moderation, "owner", listOf("queue"), PrintStream(out)))
        assertTrue(out.toString().contains(id.toString()))
        val shown = ByteArrayOutputStream()
        assertEquals(0, ModerateCommand.run(moderation, "owner", listOf("show", id.toString()), PrintStream(shown)))
        assertTrue(shown.toString().contains("go away or else"))
        val refused = ByteArrayOutputStream()
        assertEquals(2, ModerateCommand.run(moderation, "intruder", listOf("queue"), PrintStream(refused)))
        assertNotNull(refused.toString().takeIf { it.contains("Refused") })
    }

    @Test
    fun `nothing a moderator does tells the reported person who reported them`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        moderation.decide("owner", id, ModerationService.Decision.Warn, "Please stop.")
        val export = client.get("/v1/account/export") { auth(ben) }.bodyAsText()
        assertFalse(export.contains(id.toString()))
        assertFalse(export.contains("scared"))
        // The decision itself is his to see (owner R-3); who reported and what was reported are not.
        assertTrue(export.contains("Please stop."))
        // Ben made no report; read the section (the export is pretty-printed, so a text match could never fail).
        val sections = json.parseToJsonElement(export).jsonObject["sections"]!!.jsonObject
        assertTrue(sections["reportsYouMade"]!!.jsonArray.isEmpty())
        assertEquals(1, sections["moderationDecisionsAboutYou"]!!.jsonArray.size)
    }

    // ---- findings of the pre-terms review (29 Nov 2026) ----------------------------------------------------------

    @Test
    fun `the allowlist is a file - one name per line, comments ignored, a missing file means nobody`() {
        val f = java.io.File.createTempFile("moderators", ".txt")
        try {
            f.writeText("owner\n# a comment\n  second-mod  # trailing comment\n\n")
            assertEquals(setOf("owner", "second-mod"), ModerateCommand.moderatorsFromFile(f.path))
        } finally { f.delete() }
        assertTrue(ModerateCommand.moderatorsFromFile("/no/such/file").isEmpty())
        // The command no longer reads the allowlist from its environment at all (M-1).
        val source = java.io.File("src/main/kotlin/com/cirava/backend/trust/ModerateCommand.kt").readText()
        assertFalse(source.contains("getenv(\"CIRAVA_MODERATORS\")"))
    }

    @Test
    fun `claiming twice is one claim`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        assertEquals(ModerationService.Outcome.Done, moderation.claim("owner", id))
        assertEquals(ModerationService.Outcome.Done, moderation.claim("owner", id))
        assertEquals(1L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM moderation_actions WHERE action = 'Claim'") { it.getLong(1) }!! })
    }

    @Test
    fun `records follow their report - kept while it is open, gone 180 days after it closes - and late reports are counted, not deleted`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val open = client.reported(ana, ben)
        moderation.claim("owner", open)
        val closedId = client.post("/v1/reports") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SubmitReportRequest.serializer(), SubmitReportRequest(UUID.randomUUID().toString(), ReportTargets.PERSON, ben.accountId, null, null, ReportReasons.SPAM)))
        }.parse(ReportReceipt.serializer()).reportId
        moderation.decide("owner", UUID.fromString(closedId), ModerationService.Decision.Dismiss, "Not spam")

        clock.advance(181L * 86_400)
        moderation.runUpkeep()
        val left = backend.db.read { tx -> tx.query("SELECT action FROM moderation_actions ORDER BY created_at") { it.getString(1) } }
        assertEquals(listOf("Claim"), left, "the open report's claim stays; the closed report's decision went with it")
        assertEquals(ReportStatuses.UNDER_REVIEW, status(open), "a late report is never deleted for being late")
        assertEquals(1, backend.db.read { tx -> moderation.overdueCount(tx, clock.instant().minus(java.time.Duration.ofDays(ModerationService.REVIEW_TARGET_DAYS))) })
        val out = ByteArrayOutputStream()
        ModerateCommand.run(moderation, "owner", listOf("queue"), PrintStream(out))
        assertTrue(out.toString().contains("OVERDUE"))
    }

    // ---- owner decisions R-3 and R-4 (29 Nov 2026) --------------------------------------------------------------

    private fun notices(): List<Triple<String, String?, String?>> = runBlocking {
        backend.db.read { tx -> tx.query("SELECT action, notice, notice_skip_reason FROM moderation_actions WHERE notice IS NOT NULL ORDER BY created_at") { Triple(it.getString(1), it.getString(2), it.getString(3)) } }
    }

    @Test
    fun `every action on an account is emailed with the reason and how to appeal, and never the reporter, evidence or note`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val first = client.reported(ana, ben)
        sink.clear()
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", first, ModerationService.Decision.Restrict, "Repeated unwanted messages.", days = 7, note = "PRIVATE: second complaint this month"))
        val mail = sink.messagesFor("ben@example.com").single()
        assertTrue(mail.text.contains("Repeated unwanted messages."))
        assertTrue(mail.text.contains("reply to this email within 30 days"))
        assertTrue(mail.text.contains("until"))
        for (secret in listOf("PRIVATE", "go away or else", "scared", "ana", ana.accountId, first.toString())) assertFalse(mail.text.contains(secret, ignoreCase = true), secret)
        assertEquals(listOf(Triple("Restrict", "Sent", null)), notices())
        // Lifting is told too.
        sink.clear()
        moderation.lift("owner", UUID.fromString(ben.accountId), "Appeal accepted.")
        assertTrue(sink.messagesFor("ben@example.com").single().text.contains("ended early"))
    }

    @Test
    fun `a dismissal or an escalation tells nobody`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        sink.clear()
        moderation.decide("owner", id, ModerationService.Decision.Escalate, "Needs outside advice")
        moderation.decide("owner", id, ModerationService.Decision.Dismiss, "Not a breach")
        assertTrue(sink.messagesFor("ben@example.com").isEmpty())
        assertTrue(sink.messagesFor("ana@example.com").isEmpty())
        assertTrue(notices().isEmpty())
    }

    @Test
    fun `not telling the person needs a documented reason, which is recorded`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        sink.clear()
        assertTrue(moderation.decide("owner", id, ModerationService.Decision.Suspend, "Threats", notice = ModerationService.Notice(send = false)) is ModerationService.Outcome.Refused)
        assertEquals(ModerationService.Outcome.Done, moderation.decide("owner", id, ModerationService.Decision.Suspend, "Threats", notice = ModerationService.Notice(false, "Telling him now could put the reporter at risk")))
        assertTrue(sink.messagesFor("ben@example.com").isEmpty())
        assertEquals(listOf(Triple("Suspend", "Skipped", "Telling him now could put the reporter at risk")), notices())
    }

    @Test
    fun `a notice that cannot be delivered is recorded as failed`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        val failing = object : com.cirava.backend.notifications.TransactionalEmailProvider {
            override val name = "failing"
            override suspend fun send(message: com.cirava.backend.notifications.EmailMessage) = com.cirava.backend.notifications.EmailSendResult.Failed("down")
        }
        val withFailingEmail = ModerationService(backend.db, clock, backend.sessions, failing, setOf("owner"))
        assertEquals(ModerationService.Outcome.Done, withFailingEmail.decide("owner", id, ModerationService.Decision.Warn, "Please stop."))
        assertEquals(listOf(Triple("Warn", "Failed", null)), notices())
    }

    @Test
    fun `the person's export lists decisions about them, with the reason and the end, and nothing else`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val id = client.reported(ana, ben)
        val zeta = ModerationService(backend.db, clock, backend.sessions, sink, setOf("mod-zeta"))
        zeta.decide("mod-zeta", id, ModerationService.Decision.Restrict, "Repeated unwanted messages.", days = 3, note = "PRIVATE NOTE")
        val export = client.get("/v1/account/export") { auth(ben) }.bodyAsText()
        assertTrue(export.contains("moderationDecisionsAboutYou"))
        assertTrue(export.contains("Restrict"))
        assertTrue(export.contains("Repeated unwanted messages."))
        // Not the note, the moderator, the reporter's words or the report (his own message is his own content).
        for (secret in listOf("PRIVATE NOTE", "mod-zeta", "scared", id.toString())) assertFalse(export.contains(secret), secret)
        // Ana's export has none of it.
        assertFalse(client.get("/v1/account/export") { auth(ana) }.bodyAsText().contains("Repeated unwanted messages."))
    }

    @Test
    fun `the owner is alerted about overdue reports at most once a day`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.reported(ana, ben)
        val alerting = ModerationService(backend.db, clock, backend.sessions, sink, setOf("owner"), ownerAlertEmail = "owner@example.com")
        alerting.runUpkeep()
        assertTrue(sink.messagesFor("owner@example.com").isEmpty(), "nothing is late yet")
        clock.advance(15L * 86_400)
        alerting.runUpkeep(); alerting.runUpkeep()
        val alert = sink.messagesFor("owner@example.com").single()
        assertTrue(alert.text.contains("1 report(s)"))
        assertFalse(alert.text.contains("go away or else"))
        clock.advance(86_400 + 60)
        alerting.runUpkeep()
        assertEquals(2, sink.messagesFor("owner@example.com").size)
    }

    @Test
    fun `every notice says why and how to appeal, and lifting says it ended`() {
        for (action in listOf("Warn", "RemovePhoto", "ResetName", "Restrict", "Suspend")) {
            val text = ModerationNotices.text(action, "the reason", java.time.Instant.parse("2026-12-06T10:00:00Z"))
            assertTrue(text.contains("Why: the reason"), action)
            assertTrue(text.contains(ModerationNotices.APPEAL), action)
            assertTrue(text.contains(ModerationNotices.DANGER), action)
        }
        assertTrue(ModerationNotices.text("Restrict", "r", java.time.Instant.parse("2026-12-06T10:00:00Z")).contains("2026-12-06T10:00:00Z"))
        assertFalse(ModerationNotices.text("Unsuspend", "r", null).contains(ModerationNotices.APPEAL))
    }
}
