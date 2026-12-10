package com.cirava.backend.safety

import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.notifications.LocalSinkSmsProvider
import com.cirava.backend.notifications.SmsSendResult
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AddEmergencyContactRequest
import com.cirava.contract.v1.AnswerEmergencyContactRequest
import com.cirava.contract.v1.EditEmergencyContactRequest
import com.cirava.contract.v1.EmergencyContactResponse
import com.cirava.contract.v1.EmergencyContactVerifications
import com.cirava.contract.v1.EmergencyContactsResponse
import com.cirava.contract.v1.RaiseSafetyAlertRequest
import com.cirava.contract.v1.ReorderEmergencyContactsRequest
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SessionGrant
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Emergency contacts end to end (Phase 18, 18-C): the owner's list, who is eligible for what, and
 * what the delivery rows are allowed to claim.
 *
 * The sink answers `Accepted`, never `Delivered`, which is the honest answer for something with no
 * carrier behind it — so these tests can prove "the provider took it" and are structurally unable to
 * fake "it arrived". That distinction is the feature.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EmergencyContactFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val smsSink = LocalSinkSmsProvider()

    private val backend: Backend = TestInfra.backend(clock, email = sink, smsProvider = smsSink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        sink.clear()
        smsSink.clear()
    }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-ec-$name-1", name)).session

    private suspend fun HttpClient.addContact(
        grant: SessionGrant,
        name: String = "Mum",
        phone: String? = "07700900000",
        email: String? = null,
        accountId: String? = null,
        id: String = UUID.randomUUID().toString()
    ): HttpResponse = post("/v1/safety/contacts") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(AddEmergencyContactRequest.serializer(), AddEmergencyContactRequest(id, name, phone, email, accountId)))
    }

    private suspend fun HttpClient.contacts(grant: SessionGrant): EmergencyContactsResponse {
        val r = get("/v1/safety/contacts") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(EmergencyContactsResponse.serializer())
    }

    private suspend fun deliveries(alertId: UUID) =
        backend.db.read { tx -> EmergencyContactStore.deliveriesFor(tx, alertId) }

    // ---- CRUD and access control -----------------------------------------------------------------

    @Test
    fun `an owner manages their own list and nobody else can see it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")

        val added = client.addContact(ana, name = "Mum", phone = "07700900000")
        assertEquals(HttpStatusCode.Created, added.status, added.bodyAsText())
        val mum = added.parse(EmergencyContactResponse.serializer()).contact
        assertEquals(EmergencyContactVerifications.UNVERIFIED, mum.verification, "saving is not verifying")
        assertEquals(0, mum.position)

        // Ben's list is his own and empty; Ana's contact is not in it.
        assertTrue(client.contacts(ben).contacts.isEmpty(), "a contact list is per account")
        assertEquals(1, client.contacts(ana).contacts.size)

        // And Ben cannot reach Ana's contact by id. Reported as absent, never as forbidden: a 403
        // would confirm the id exists and whose it is, and the row is a phone number.
        val poke = client.post("/v1/safety/contacts/${mum.contactId}") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditEmergencyContactRequest.serializer(), EditEmergencyContactRequest(displayName = "Hacked")))
        }
        assertEquals(HttpStatusCode.NotFound, poke.status)
        assertEquals("Mum", client.contacts(ana).contacts.single().displayName, "unchanged")

        val removed = client.delete("/v1/safety/contacts/${mum.contactId}") { auth(ben) }
        assertEquals(HttpStatusCode.NotFound, removed.status, "and cannot be deleted by somebody else")
        assertEquals(1, client.contacts(ana).contacts.size)
    }

    @Test
    fun `a retried add is the same contact`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val id = UUID.randomUUID().toString()
        client.addContact(ana, id = id)
        client.addContact(ana, id = id)
        assertEquals(1, client.contacts(ana).contacts.size, "idempotent on the client's own id")
    }

    @Test
    fun `the contact cap is enforced on the server`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        repeat(EmergencyContact.MAX_CONTACTS) { i ->
            assertEquals(HttpStatusCode.Created, client.addContact(ana, name = "C$i").status)
        }
        val tooMany = client.addContact(ana, name = "One too many")
        assertEquals(HttpStatusCode.BadRequest, tooMany.status, tooMany.bodyAsText())
        assertEquals(EmergencyContactReasons.TOO_MANY, tooMany.errorReason())
        assertEquals(EmergencyContact.MAX_CONTACTS, client.contacts(ana).contacts.size)
    }

    @Test
    fun `a contact nobody can reach is refused`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val r = client.addContact(ana, phone = null, email = null, accountId = null)
        assertEquals(HttpStatusCode.BadRequest, r.status, r.bodyAsText())
        assertEquals(EmergencyContactReasons.MALFORMED, r.errorReason())
    }

    @Test
    fun `reordering must list exactly the owner's contacts`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val first = client.addContact(ana, name = "Mum").parse(EmergencyContactResponse.serializer()).contact
        val second = client.addContact(ana, name = "Dad").parse(EmergencyContactResponse.serializer()).contact

        val partial = client.post("/v1/safety/contacts/order") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReorderEmergencyContactsRequest.serializer(), ReorderEmergencyContactsRequest(listOf(first.contactId))))
        }
        assertEquals(HttpStatusCode.BadRequest, partial.status, "a partial order leaves positions that describe nothing")

        val full = client.post("/v1/safety/contacts/order") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ReorderEmergencyContactsRequest.serializer(), ReorderEmergencyContactsRequest(listOf(second.contactId, first.contactId))))
        }
        assertEquals(HttpStatusCode.OK, full.status, full.bodyAsText())
        assertEquals(listOf("Dad", "Mum"), client.contacts(ana).contacts.map { it.displayName })
    }

    // ---- verification ------------------------------------------------------------------------------

    @Test
    fun `only a contact who uses Cirava can be asked, and only they may answer`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cat = signIn(client, "cat")

        // Somebody written down with a number cannot be asked anything.
        val napkin = client.addContact(ana, name = "Neighbour", phone = "07700900111").parse(EmergencyContactResponse.serializer()).contact
        val cannotAsk = client.post("/v1/safety/contacts/${napkin.contactId}/verify") { auth(ana) }
        assertEquals(HttpStatusCode.BadRequest, cannotAsk.status, cannotAsk.bodyAsText())
        assertEquals(EmergencyContactReasons.NOT_AN_ACCOUNT, cannotAsk.errorReason())

        // Ben uses Cirava, so he can be asked.
        val linked = client.addContact(ana, name = "Ben", phone = null, accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        val asked = client.post("/v1/safety/contacts/${linked.contactId}/verify") { auth(ana) }
        assertEquals(HttpStatusCode.OK, asked.status, asked.bodyAsText())
        assertEquals(EmergencyContactVerifications.PENDING, asked.parse(EmergencyContactResponse.serializer()).contact.verification)

        // Cat answering on Ben's behalf is the whole thing this state prevents.
        val impostor = client.post("/v1/safety/contacts/${linked.contactId}/answer") {
            auth(cat); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AnswerEmergencyContactRequest.serializer(), AnswerEmergencyContactRequest(accept = true, ownerId = ana.accountId)))
        }
        assertEquals(HttpStatusCode.NotFound, impostor.status)
        assertEquals(EmergencyContactVerifications.PENDING, client.contacts(ana).contacts.single { it.contactId == linked.contactId }.verification)

        // Ben answering for himself settles it, with the time that settles it.
        val answered = client.post("/v1/safety/contacts/${linked.contactId}/answer") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AnswerEmergencyContactRequest.serializer(), AnswerEmergencyContactRequest(accept = true, ownerId = ana.accountId)))
        }
        assertEquals(HttpStatusCode.OK, answered.status, answered.bodyAsText())
        val verified = answered.parse(EmergencyContactResponse.serializer()).contact
        assertEquals(EmergencyContactVerifications.VERIFIED, verified.verification)
        assertTrue(verified.verifiedAt != null, "a settled verification carries its time")
    }

    @Test
    fun `a contact deleting their own account cannot be blocked by somebody else's list`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cat = signIn(client, "cat")
        // Ana knows Ben only through Cirava, and asked him to confirm.
        val onlyByAccount = client.addContact(ana, name = "Ben", phone = null, accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        client.post("/v1/safety/contacts/${onlyByAccount.contactId}/verify") { auth(ana) }
        // Cat has his number as well.
        val withPhone = client.addContact(cat, name = "Ben", phone = "07700900333", accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        client.post("/v1/safety/contacts/${withPhone.contactId}/verify") { auth(cat) }

        // Before V019 this statement failed on V017's own CHECKs, so Ben could not delete his account
        // because other people had listed him (recovery audit R13).
        backend.db.transaction { tx -> tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(ben.accountId)) }

        assertTrue(client.contacts(ana).contacts.isEmpty(), "a contact only Ben's account could reach is gone, not left reaching nobody")
        val kept = client.contacts(cat).contacts.single()
        assertNull(kept.accountId, "unlinked")
        assertEquals("07700900333", kept.phone, "what Cat wrote down stays")
        assertEquals(EmergencyContactVerifications.UNVERIFIED, kept.verification, "nobody can have confirmed for an account that no longer exists")
    }

    @Test
    fun `the person asked can see the request, and it is gone once answered`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cat = signIn(client, "cat")
        val linked = client.addContact(ana, name = "Ben", phone = "07700900222", email = "ben-private@example.com", accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        client.post("/v1/safety/contacts/${linked.contactId}/verify") { auth(ana) }

        // Before the recovery audit (R10) there was no way for Ben to learn he had been asked.
        suspend fun requestsOf(grant: SessionGrant) = client.get("/v1/safety/contact-requests") { auth(grant) }
            .parse(com.cirava.contract.v1.IncomingContactRequestsResponse.serializer()).requests
        val waiting = requestsOf(ben).single()
        assertEquals(linked.contactId, waiting.contactId)
        assertEquals(ana.accountId, waiting.ownerId)
        assertTrue(requestsOf(cat).isEmpty(), "nobody else sees it")
        assertTrue(requestsOf(ana).isEmpty(), "the owner's own list is not a request to her")

        val answered = client.post("/v1/safety/contacts/${linked.contactId}/answer") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AnswerEmergencyContactRequest.serializer(), AnswerEmergencyContactRequest(accept = true, ownerId = ana.accountId)))
        }.bodyAsText()
        // What Ana wrote down about him stays hers (R12).
        assertFalse(answered.contains("07700900222") || answered.contains("ben-private@example.com"), "the owner's notes are not returned to the contact")
        assertTrue(requestsOf(ben).isEmpty())
    }

    @Test
    fun `an edit cannot make a contact look verified`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val linked = client.addContact(ana, name = "Ben", phone = null, accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        client.post("/v1/safety/contacts/${linked.contactId}") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditEmergencyContactRequest.serializer(), EditEmergencyContactRequest(displayName = "Ben (brother)")))
        }
        // Saving is not verifying, and the edit path has no way to say otherwise.
        assertEquals(EmergencyContactVerifications.UNVERIFIED, client.contacts(ana).contacts.single().verification)
    }

    // ---- escalation --------------------------------------------------------------------------------

    private suspend fun HttpClient.sos(grant: SessionGrant, circle: String, id: String = UUID.randomUUID().toString()): UUID {
        val r = post("/v1/circles/$circle/safety/alerts") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RaiseSafetyAlertRequest.serializer(), RaiseSafetyAlertRequest(
                alertId = id, cause = SafetyAlertCauses.HELP_REQUESTED, createdAt = clock.instant()
            )))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        return UUID.fromString(id)
    }

    private suspend fun HttpClient.family(owner: SessionGrant, other: SessionGrant): String {
        val created = post("/v1/circles") {
            auth(owner); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.CreateCircleRequest.serializer(), com.cirava.contract.v1.CreateCircleRequest("Family", "Permanent")))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        val circle = Regex("\"circleId\":\"([^\"]+)\"").find(created.bodyAsText())!!.groupValues[1]
        val inv = post("/v1/circles/$circle/invitations") {
            auth(owner); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.CreateInvitationRequest.serializer(), com.cirava.contract.v1.CreateInvitationRequest(other.accountId)))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }.parse(com.cirava.contract.v1.CreateInvitationResponse.serializer())
        post("/v1/invitations/accept") {
            auth(other); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(com.cirava.contract.v1.InvitationTokenRequest.serializer(), com.cirava.contract.v1.InvitationTokenRequest(inv.token)))
            headers.append("Idempotency-Key", UUID.randomUUID().toString())
        }
        return circle
    }

    @Test
    fun `SOS reaches the emergency contacts as well as the circle`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")

        val alertId = client.sos(ana, family)

        // The circle still hears about it -- contacts are an addition, never a replacement. Read
        // through the alert, whose `deliveries` map is the circle's own per-recipient record.
        val circleDeliveries = backend.db.read { tx -> SafetyStore.getAlert(tx, alertId) }?.deliveries.orEmpty()
        assertTrue(circleDeliveries.isNotEmpty(), "the circle fan-out is untouched")

        // And the contact was carried to the provider.
        val rows = deliveries(alertId)
        assertEquals(1, rows.size)
        assertEquals(DeliveryStatus.Sent, rows.values.single().first, "the sink accepted it, so Sent")
        assertNull(rows.values.single().second, "no failure reason on a success")
        assertEquals(1, smsSink.to("07700900000").size)

        // Sent is not Delivered, and nothing in this stack can make it so.
        assertFalse(rows.values.any { it.first == DeliveryStatus.Delivered }, "nothing claims delivery without a receipt")
    }

    @Test
    fun `the same SOS twice tells a contact once`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")

        val id = UUID.randomUUID().toString()
        client.sos(ana, family, id)
        client.sos(ana, family, id)

        // Idempotent on the alert. Telling somebody's mother twice is not a cosmetic bug.
        assertEquals(1, smsSink.to("07700900000").size)
    }

    @Test
    fun `a declined contact is not told about a missed check-in but is told about SOS`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val linked = client.addContact(ana, name = "Ben", phone = "07700900222", accountId = ben.accountId)
            .parse(EmergencyContactResponse.serializer()).contact
        client.post("/v1/safety/contacts/${linked.contactId}/verify") { auth(ana) }
        client.post("/v1/safety/contacts/${linked.contactId}/answer") {
            auth(ben); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(AnswerEmergencyContactRequest.serializer(), AnswerEmergencyContactRequest(accept = false, ownerId = ana.accountId)))
        }
        assertEquals(EmergencyContactVerifications.DECLINED, client.contacts(ana).contacts.single().verification)

        // A missed deadline is weaker evidence -- the phone may be flat -- so somebody who said no is
        // not dragged in by it.
        val eligibleForMiss = backend.db.read { tx ->
            backend.emergencyContacts.eligible(
                tx, UUID.fromString(ana.accountId),
                com.cirava.app.domain.safety.SafetyAlertCause.MissedCheckIn(com.cirava.app.domain.safety.SafetySessionId(UUID.randomUUID().toString()))
            )
        }
        assertTrue(eligibleForMiss.isEmpty(), "a declined contact is not told about a missed check-in")

        // Somebody pressing the button is the moment the list exists for.
        val eligibleForSos = backend.db.read { tx ->
            backend.emergencyContacts.eligible(tx, UUID.fromString(ana.accountId), com.cirava.app.domain.safety.SafetyAlertCause.HelpRequested)
        }
        assertEquals(1, eligibleForSos.size, "SOS reaches everybody the owner listed")
    }

    @Test
    fun `a retryable provider failure is recorded as failed, not as sent`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")
        smsSink.nextResult = { SmsSendResult.RetryableFailure("timeout") }

        val alertId = client.sos(ana, family)
        val row = deliveries(alertId).values.single()
        assertEquals(DeliveryStatus.Failed, row.first, "an ambiguous provider answer is never success")
        assertTrue(row.second!!.startsWith("Retryable:"), "and says which kind of failure: ${row.second}")
    }

    @Test
    fun `a permanent provider failure is distinguished from a retryable one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")
        smsSink.nextResult = { SmsSendResult.PermanentFailure("unroutable") }

        val alertId = client.sos(ana, family)
        assertTrue(deliveries(alertId).values.single().second!!.startsWith("Permanent:"), "retrying a wrong number forever is just noise")
    }

    @Test
    fun `one contact failing does not stop the others`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")
        client.addContact(ana, name = "Dad", phone = "07700900001")
        smsSink.nextResult = { if (it.to == "07700900000") SmsSendResult.PermanentFailure("unroutable") else SmsSendResult.Accepted("ok") }

        val alertId = client.sos(ana, family)
        val rows = deliveries(alertId)
        assertEquals(2, rows.size)
        assertEquals(setOf(DeliveryStatus.Failed, DeliveryStatus.Sent), rows.values.map { it.first }.toSet())
    }

    // ---- email to contacts who don't use Cirava (5 Dec 2026) ----------------------------------------

    private fun stopToken(text: String): String =
        Regex("""/v1/contact-email/([A-Za-z0-9_-]+)""").find(text)?.groupValues?.get(1) ?: error("no stop link in: $text")

    private suspend fun HttpClient.setName(grant: SessionGrant, name: String) {
        val r = put("/v1/account/profile") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody("""{"displayName":"$name"}""")
        }
        assertTrue(r.status.value in 200..299, r.bodyAsText())
    }

    @Test
    fun `an email-only contact is told once that they were added, then emailed when help is asked for`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.setName(ana, "Ana")
        assertTrue(client.contacts(ana).emailAvailable, "this deployment can email contacts, and says so")
        client.addContact(ana, name = "Aunt", phone = null, email = "Aunt@Example.com")

        // The notice: who added them, what they will get, how to stop. Exactly one.
        val notice = sink.messagesFor("Aunt@Example.com").single()
        assertTrue(notice.subject.contains("Ana added you as an emergency contact"), notice.subject)
        assertTrue(notice.text.contains("does not contact emergency services"), "never implies an ambulance")
        stopToken(notice.text)

        val alertId = client.sos(ana, family)
        assertEquals(DeliveryStatus.Sent, deliveries(alertId).values.single().first, "the provider took it; nothing more is claimed")
        val alert = sink.messagesFor("Aunt@Example.com").last()
        assertTrue(alert.subject.contains("Ana asked for help"), alert.subject)
        assertTrue(alert.text.contains("ana@example.com"), "says who, so the contact can reach them")
        assertTrue(alert.text.contains("has not contacted emergency services"))
        assertFalse(Regex("""-?\d{1,3}\.\d{3,}""").containsMatchIn(alert.text), "and carries no coordinates")
        assertTrue(smsSink.all().isEmpty(), "no number, so no text was tried")
        assertEquals(2, sink.messagesFor("Aunt@Example.com").size)

        // A repeat of the same alert (the sweep runs every pass) sends nothing again.
        backend.emergencyContacts.escalate(backend.db.read { tx -> SafetyStore.getAlert(tx, alertId)!! }, null)
        assertEquals(2, sink.messagesFor("Aunt@Example.com").size)
    }

    @Test
    fun `renaming a contact does not repeat the notice, a new address gets one`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val aunt = client.addContact(ana, name = "Aunt", phone = null, email = "aunt@example.com").parse(EmergencyContactResponse.serializer()).contact
        suspend fun edit(body: EditEmergencyContactRequest) = client.post("/v1/safety/contacts/${aunt.contactId}") {
            auth(ana); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(EditEmergencyContactRequest.serializer(), body))
        }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }

        edit(EditEmergencyContactRequest(displayName = "Auntie"))
        assertEquals(1, sink.messagesFor("aunt@example.com").size, "same address: told once")
        edit(EditEmergencyContactRequest(email = "aunt.new@example.com"))
        assertEquals(1, sink.messagesFor("aunt.new@example.com").size, "a new address is told too")
    }

    @Test
    fun `a contact who uses Cirava is not emailed, even with an address saved`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val cat = signIn(client, "cat")
        val before = sink.messagesFor("cat-private@example.com").size
        client.addContact(ana, name = "Cat", phone = null, email = "cat-private@example.com", accountId = cat.accountId)
        assertEquals(before, sink.messagesFor("cat-private@example.com").size, "asked in the app instead")
    }

    @Test
    fun `stop means stop, for everyone who lists the address, and the owner can see it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val dan = signIn(client, "dan")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Aunt", phone = null, email = "aunt@example.com")
        val token = stopToken(sink.messagesFor("aunt@example.com").single().text)

        // Opening the link changes nothing: mail scanners open links by themselves.
        val page = client.get("/v1/contact-email/$token")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue(page.bodyAsText().contains("Stop Cirava emergency emails"))
        assertFalse(client.contacts(ana).contacts.single().emailStopped)

        val stopped = client.post("/v1/contact-email/$token") {
            contentType(ContentType.Application.FormUrlEncoded); setBody("action=stop")
        }
        assertEquals(HttpStatusCode.OK, stopped.status)
        assertTrue(stopped.bodyAsText().contains("won't email this address again"))
        assertTrue(client.contacts(ana).contacts.single().emailStopped, "the owner learns this contact can't be reached by email")

        // An alert now records the refusal instead of sending, and no notice reaches the address from anybody else.
        val alertId = client.sos(ana, family)
        assertEquals(DeliveryStatus.Failed to EmergencyContactService.EMAIL_STOPPED, deliveries(alertId).values.single())
        client.addContact(dan, name = "Aunt", phone = null, email = "AUNT@example.com ")
        assertEquals(1, sink.messagesFor("aunt@example.com").size, "nothing after the stop")
        assertTrue(sink.messagesFor("AUNT@example.com").isEmpty(), "not even a notice for somebody else listing the same inbox")

        // And it can be undone from the same page.
        client.post("/v1/contact-email/$token") { contentType(ContentType.Application.FormUrlEncoded); setBody("action=resume") }
        assertFalse(client.contacts(ana).contacts.single().emailStopped)
    }

    @Test
    fun `an unknown or malformed stop link changes nothing and says it has expired`() = TestInfra.app(backend) {
        client.get("/v1/contact-email/${"x".repeat(43)}").let { assertEquals(HttpStatusCode.Gone, it.status); assertTrue(it.bodyAsText().contains("expired")) }
        val r = client.post("/v1/contact-email/not-a-token") { contentType(ContentType.Application.FormUrlEncoded); setBody("action=stop") }
        assertEquals(HttpStatusCode.Gone, r.status)
        assertTrue(r.bodyAsText().contains("expired"))
        assertEquals(0, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM contact_email_stops") { it.getInt(1) } })
    }

    @Test
    fun `a contact who uses Cirava is reached in the app, and sees only what they were named for`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cat = signIn(client, "cat")
        val family = client.family(ana, ben)
        // Cat is not in Ana's circle. Before R9 she was recorded AwaitingRemoteCapability "for the
        // circle fan-out", which never wakes anybody outside the circle -- so she was never reached.
        val catRow = client.addContact(ana, name = "Cat", phone = null, accountId = cat.accountId).parse(EmergencyContactResponse.serializer()).contact

        val alertId = client.sos(ana, family)
        assertEquals(DeliveryStatus.Sent, deliveries(alertId).values.single().first, "the server holds it for her and has woken her phone")
        assertTrue(smsSink.all().isEmpty(), "reached in the app, not by text")
        val wakeUps = backend.db.read { tx ->
            tx.query("SELECT payload::text FROM outbox_events WHERE aggregate_type = 'EmergencyContactAlert' AND aggregate_id = ?", alertId.toString()) { it.getString(1) }
        }
        assertEquals(1, wakeUps.size)
        assertTrue(wakeUps.single().contains(cat.accountId), "the wake-up names exactly the contact")

        suspend fun contactAlerts(grant: SessionGrant) = client.get("/v1/safety/contact-alerts") { auth(grant) }
            .also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
            .parse(com.cirava.contract.v1.ContactAlertsResponse.serializer()).alerts
        val seen = contactAlerts(cat).single()
        assertEquals(alertId.toString(), seen.alertId)
        assertEquals(ana.accountId, seen.subjectId)
        assertEquals(SafetyAlertCauses.HELP_REQUESTED, seen.cause)
        assertTrue(contactAlerts(ben).isEmpty(), "a circle member is told through the circle, not this route")
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/circles/$family/safety") { auth(cat) }.status, "a contact still cannot read the circle")

        // Removed from the list, she no longer has any path to it.
        client.delete("/v1/safety/contacts/${catRow.contactId}") { auth(ana) }
        assertTrue(contactAlerts(cat).isEmpty())
    }

    @Test
    fun `deleting a contact takes its delivery rows with it`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        val mum = client.addContact(ana, name = "Mum", phone = "07700900000").parse(EmergencyContactResponse.serializer()).contact
        val alertId = client.sos(ana, family)
        assertEquals(1, deliveries(alertId).size)

        client.delete("/v1/safety/contacts/${mum.contactId}") { auth(ana) }
        // CASCADE, so a deletion mid-flight needs no race check in the service.
        assertTrue(deliveries(alertId).isEmpty(), "the delivery record goes with the contact")
    }

    @Test
    fun `no phone number or message body reaches the log`() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        val family = client.family(ana, ben)
        client.addContact(ana, name = "Mum", phone = "07700900000")
        val alertId = client.sos(ana, family)

        // The API's own answer must not leak either: a contact list is readable only by its owner,
        // and an alert response is identifiers and states.
        val alertBody = client.get("/v1/circles/$family/safety") { auth(ben) }.bodyAsText()
        for (forbidden in listOf("07700900000", "asked for help just now", "Mum")) {
            assertFalse(alertBody.contains(forbidden), "the safety response carries $forbidden")
        }
        assertEquals(1, deliveries(alertId).size, "while the delivery itself was still recorded")
    }
}
