package com.cirava.backend.privacy

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AddEmergencyContactRequest
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.CreateAnnouncementRequest
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.CreateTaskRequest
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.LocationPointDto
import com.cirava.contract.v1.PrivacyLimits
import com.cirava.contract.v1.PrivacySummaryResponse
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.PushTokenRequest
import com.cirava.contract.v1.SafetySessionKinds
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.StartCallRequest
import com.cirava.contract.v1.StartSafetySessionRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.util.UUID

/**
 * Data rights end to end (docs/adr/0051): the inventory names every table, the export is the person's
 * own data and nothing secret or anybody else's, and deleting an account leaves no trace of it in any
 * column of any table except the remainders the inventory names and justifies.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PrivacyFlowTest {

    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val inventory = File("../docs/privacy/data-inventory.md").readText()

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; TestInfra.clearRedis(); sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-priv-$name-1", name)).session

    private suspend fun <T> HttpClient.mutate(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse =
        post(path) { auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }

    private suspend fun HttpClient.circle(owner: SessionGrant, name: String, vararg others: SessionGrant): String {
        val circle = mutate("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest(name, "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = mutate("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, mutate("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    private suspend fun ok(r: HttpResponse) = assertTrue(r.status.value in 200..299, "${r.status} ${r.bodyAsText().take(300)}")

    /**
     * Gives [dee] data in as many tables as the API reaches, with [ana] on the other side of everything
     * shared: circles both ways, location both ways, a conversation, a call, the planner, safety,
     * an emergency contact, a push registration, idempotent writes.
     */
    private suspend fun HttpClient.populate(dee: SessionGrant, ana: SessionGrant): Pair<String, String> {
        val deesCircle = circle(dee, "Dee's", ana)
        val anasCircle = circle(ana, "Ana's", dee)
        ok(put("/v1/push/token") { auth(dee); contentType(ContentType.Application.Json); setBody(json.encodeToString(PushTokenRequest.serializer(), PushTokenRequest("fcm", "dee-push-token-" + "x".repeat(40)))) })
        for ((granter, recipient) in listOf(dee to ana, ana to dee)) {
            ok(post("/v1/circles/$anasCircle/location-grants") { auth(granter); contentType(ContentType.Application.Json); setBody(json.encodeToString(CreateLocationGrantRequest.serializer(), CreateLocationGrantRequest(recipient.accountId, null))) })
        }
        ok(post("/v1/location/publish") { auth(dee); contentType(ContentType.Application.Json); setBody(json.encodeToString(PublishLocationRequest.serializer(), PublishLocationRequest(listOf(LocationPointDto(1, 31.52, 74.35, clock.instant().minusSeconds(30), 10f, "Gnss", "Precise", false))))) })
        ok(get("/v1/circles/$anasCircle/locations") { auth(ana) })
        ok(get("/v1/circles/$anasCircle/locations") { auth(dee) })
        val conversation = post("/v1/conversations/direct/${ana.accountId}") { auth(dee); header("Idempotency-Key", UUID.randomUUID().toString()) }
            .parse(ConversationResponseBody.serializer()).conversation.conversationId
        ok(mutate("/v1/conversations/$conversation/messages", dee, SendMessageRequest.serializer(), SendMessageRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "Dee's own words", clock.instant())))
        ok(mutate("/v1/conversations/$conversation/messages", ana, SendMessageRequest.serializer(), SendMessageRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "Ana's own words", clock.instant())))
        val call = post("/v1/calls") { auth(dee); contentType(ContentType.Application.Json); setBody(json.encodeToString(StartCallRequest.serializer(), StartCallRequest(UUID.randomUUID().toString(), conversation, "Audio", "v=0\r\na=candidate:1 1 udp 1 10.0.0.2 4000 typ host\r\n"))) }
        ok(call)
        ok(mutate("/v1/circles/$anasCircle/tasks", dee, CreateTaskRequest.serializer(), CreateTaskRequest(UUID.randomUUID().toString(), "Dee's task")))
        ok(mutate("/v1/circles/$anasCircle/announcements", dee, CreateAnnouncementRequest.serializer(), CreateAnnouncementRequest(UUID.randomUUID().toString(), "Dee says hello")))
        ok(mutate("/v1/circles/$anasCircle/safety/sessions", dee, StartSafetySessionRequest.serializer(), StartSafetySessionRequest(UUID.randomUUID().toString(), SafetySessionKinds.CHECK_IN, note = "walking home", createdAt = clock.instant(), expectedUntil = clock.instant().plusSeconds(1800))))
        ok(mutate("/v1/safety/contacts", dee, AddEmergencyContactRequest.serializer(), AddEmergencyContactRequest(UUID.randomUUID().toString(), "Dee's sister", phone = "+923001234567")))
        ok(mutate("/v1/safety/contacts", ana, AddEmergencyContactRequest.serializer(), AddEmergencyContactRequest(UUID.randomUUID().toString(), "Dee", accountId = dee.accountId)))
        return deesCircle to anasCircle
    }

    // ---- the inventory ---------------------------------------------------------------------------------

    @Test
    fun `the inventory names every table, and no table it does not have`() {
        val tables = runBlocking {
            backend.db.read { tx ->
                tx.query("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name NOT IN ('flyway_schema_history', 'spatial_ref_sys')") { it.getString(1) }
            }
        }.toSortedSet()
        val documented = Regex("""^\| `([a-z_]+)` \|""", RegexOption.MULTILINE).findAll(inventory.substringBefore("## Accepted remainders")).map { it.groupValues[1] }.toSortedSet()
        assertEquals(tables, documented, "docs/privacy/data-inventory.md must list exactly the tables that exist")
    }

    // ---- export ----------------------------------------------------------------------------------------

    @Test
    fun `the export is the person's own data, and nothing secret or anybody else's`() = TestInfra.app(backend) {
        val dee = signIn(client, "dee"); val ana = signIn(client, "ana")
        client.populate(dee, ana)
        val r = client.get("/v1/account/export") { auth(dee) }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.headers[HttpHeaders.ContentDisposition]!!.contains("cirava-data-"))
        val text = r.bodyAsText()
        val doc = json.parseToJsonElement(text).jsonObject
        val sections = doc["sections"]!!.jsonObject
        assertEquals("dee@example.com", sections["account"]!!.jsonArray.single().jsonObject["email"]!!.jsonPrimitive.content)
        assertEquals(listOf("Dee's own words"), sections["messagesYouWrote"]!!.jsonArray.map { it.jsonObject["body"]!!.jsonPrimitive.content })
        assertFalse(text.contains("Ana's own words"), "another person's message is not in it")
        assertEquals(31.52, sections["latestLocation"]!!.jsonArray.single().jsonObject["latitude"]!!.jsonPrimitive.content.toDouble(), 1e-6)
        assertEquals("+923001234567", sections["emergencyContacts"]!!.jsonArray.single().jsonObject["phone"]!!.jsonPrimitive.content)
        assertEquals(1, sections["listedYouAsContact"]!!.jsonArray.size, "people who listed Dee are part of Dee's picture")
        assertEquals(2, sections["locationSharing"]!!.jsonArray.size)
        assertTrue((sections["locationAccessLog"] as JsonArray).isNotEmpty(), "who viewed Dee's location is Dee's to know")
        for (secret in listOf("token_hash", "code_hash", "dee-push-token", "attested_credential", "credential_id", "challenge", "v=0", "refresh")) {
            assertFalse(text.contains(secret), "the export contains '$secret'")
        }
        val pushes = sections["pushRegistrations"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("platform", "registered_at", "updated_at"), pushes.keys)
    }

    @Test
    fun `the privacy summary counts the person's rows and says how long each is kept`() = TestInfra.app(backend) {
        val dee = signIn(client, "dee"); val ana = signIn(client, "ana")
        client.populate(dee, ana)
        val summary = client.get("/v1/account/privacy") { auth(dee) }.parse(PrivacySummaryResponse.serializer())
        val byKey = summary.sections.associateBy { it.key }
        assertEquals(1, byKey["messagesYouWrote"]!!.count)
        assertEquals(1, byKey["latestLocation"]!!.count)
        assertEquals(1, byKey["emergencyContacts"]!!.count)
        assertTrue(byKey["locationHistory"]!!.kept.startsWith("1 day"))
        assertTrue(summary.sections.all { it.kept.isNotBlank() })
    }

    @Test
    fun `exporting is limited per account per hour`() = TestInfra.app(backend) {
        val dee = signIn(client, "dee")
        repeat(PrivacyLimits.EXPORTS_PER_HOUR.toInt()) { assertEquals(HttpStatusCode.OK, client.get("/v1/account/export") { auth(dee) }.status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/account/export") { auth(dee) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account/export").status)
    }

    // ---- deletion ---------------------------------------------------------------------------------------

    @Test
    fun `a deleted account leaves no trace in any column of any table, except the remainders the inventory justifies`() = TestInfra.app(backend) {
        val dee = signIn(client, "dee"); val ana = signIn(client, "ana")
        client.populate(dee, ana)
        ok(client.delete("/v1/account") { auth(dee) })
        clock.advance(backend.config.auth.deletionGrace.seconds + 60)
        assertEquals(1, backend.accounts.purgeDueDeletions())

        val allowed = Regex("""^- `([a-z_]+\.[a-z_]+)`""", RegexOption.MULTILINE).findAll(inventory.substringAfter("## Accepted remainders")).map { it.groupValues[1] }.toSet()
        val hits = traces(listOf(dee.accountId, "dee@example.com"))
        val unexplained = hits - allowed
        assertTrue(unexplained.isEmpty(), "traces of the deleted account with no justification in the inventory: $unexplained")

        // And what was Ana's stays Ana's.
        val anasWords = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM messages WHERE body = 'Ana''s own words'") { it.getInt(1) } }
        assertEquals(1, anasWords)
    }

    /** Every `table.column` (uuid, text, jsonb, arrays) holding any of [needles] anywhere in its text form. */
    private suspend fun traces(needles: List<String>): Set<String> = backend.db.read { tx ->
        val columns = tx.query(
            """SELECT c.table_name, c.column_name FROM information_schema.columns c
               JOIN information_schema.tables t ON t.table_name = c.table_name AND t.table_schema = c.table_schema
               WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE' AND c.table_name NOT IN ('flyway_schema_history', 'spatial_ref_sys')
                 AND c.data_type IN ('uuid', 'text', 'jsonb', 'json', 'ARRAY', 'character varying')"""
        ) { it.getString(1) to it.getString(2) }
        columns.filter { (table, column) ->
            needles.any { needle -> (tx.queryOne("SELECT count(*) FROM $table WHERE \"$column\"::text ILIKE ?", "%$needle%") { it.getInt(1) } ?: 0) > 0 }
        }.map { (t, c) -> "$t.$c" }.toSet()
    }

    @Test
    fun `nothing is deleted while the grace period runs, and signing in again cancels it`() = TestInfra.app(backend) {
        val dee = signIn(client, "dee")
        ok(client.delete("/v1/account") { auth(dee) })
        clock.advance(backend.config.auth.deletionGrace.seconds - 60)
        assertEquals(0, backend.accounts.purgeDueDeletions())
        val back = signIn(client, "dee")
        assertEquals(dee.accountId, back.accountId)
        clock.advance(120)
        assertEquals(0, backend.accounts.purgeDueDeletions(), "the person came back")
        val summary = client.get("/v1/account/privacy") { auth(back) }.parse(PrivacySummaryResponse.serializer())
        assertEquals(null, summary.deletionScheduledFor)
    }
}
