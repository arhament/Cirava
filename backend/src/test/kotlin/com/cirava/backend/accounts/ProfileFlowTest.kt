package com.cirava.backend.accounts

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
import com.cirava.contract.v1.DisplayNames
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.PeopleResponse
import com.cirava.contract.v1.ProfileReasons
import com.cirava.contract.v1.ProfileResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.UpdateProfileRequest
import io.ktor.client.HttpClient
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Display names (docs/adr/0053): only the person sets theirs; only active circle-mates see it; a
 * stranger, an invitee or a former circle-mate does not; the email never appears; the export carries
 * it; and it is gone with the account.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProfileFlowTest {
    private val sink = LocalSinkEmailProvider()
    private val clock = MutableClock()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun signIn(client: HttpClient, name: String) =
        IdentityClient.signIn(client, sink, "$name@example.com", IdentityClient.device("device-prof-$name-1", name)).session

    private suspend fun <T> HttpClient.send(path: String, grant: SessionGrant, serializer: KSerializer<T>, body: T): HttpResponse = post(path) {
        auth(grant); header("Idempotency-Key", UUID.randomUUID().toString()); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(serializer, body))
    }

    private suspend fun HttpClient.name(grant: SessionGrant, name: String?): HttpResponse = put("/v1/account/profile") {
        auth(grant); contentType(ContentType.Application.Json)
        setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest(name)))
    }

    private suspend fun HttpClient.people(grant: SessionGrant): Map<String, String> =
        get("/v1/people") { auth(grant) }.parse(PeopleResponse.serializer()).people.associate { it.accountId to it.displayName }

    private suspend fun HttpClient.circle(owner: SessionGrant, vararg others: SessionGrant): String {
        val circle = send("/v1/circles", owner, CreateCircleRequest.serializer(), CreateCircleRequest("Family", "Permanent"))
            .parse(CircleMutationResponse.serializer()).view.circle.circleId
        for (other in others) {
            val inv = send("/v1/circles/$circle/invitations", owner, CreateInvitationRequest.serializer(), CreateInvitationRequest(other.accountId))
                .parse(CreateInvitationResponse.serializer())
            assertEquals(HttpStatusCode.OK, send("/v1/invitations/accept", other, InvitationTokenRequest.serializer(), InvitationTokenRequest(inv.token)).status)
        }
        return circle
    }

    @Test
    fun aNameIsYoursToSet_andIsCleanedOrRefused() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        assertNull(client.get("/v1/account/profile") { auth(ana) }.parse(ProfileResponse.serializer()).displayName)
        assertEquals("Ana Khan", client.name(ana, "  Ana   Khan ").parse(ProfileResponse.serializer()).displayName)
        val tooLong = client.name(ana, "x".repeat(DisplayNames.MAX_LENGTH + 1))
        assertEquals(HttpStatusCode.BadRequest, tooLong.status)
        assertTrue(tooLong.bodyAsText().contains(ProfileReasons.INVALID_NAME))
        // A direction override can make one name render as another; control characters can hide text.
        assertEquals(HttpStatusCode.BadRequest, client.name(ana, "Ana‮nahk").status)
        assertEquals(HttpStatusCode.BadRequest, client.name(ana, "Ana\u0007").status)
        assertEquals(HttpStatusCode.BadRequest, client.name(ana, "...").status)
        assertEquals("Ana Khan", client.get("/v1/account/profile") { auth(ana) }.parse(ProfileResponse.serializer()).displayName, "a refused name changes nothing")
        assertNull(client.name(ana, "   ").parse(ProfileResponse.serializer()).displayName, "blank clears it")
        assertEquals(HttpStatusCode.Unauthorized, client.put("/v1/account/profile") { contentType(ContentType.Application.Json); setBody("""{"displayName":"x"}""") }.status)
    }

    @Test
    fun onlyActiveCircleMatesSeeAName_andNeverAnEmail() = TestInfra.app(backend) {
        val ana = signIn(client, "ana")
        val ben = signIn(client, "ben")
        val cai = signIn(client, "cai")
        client.name(ana, "Ana"); client.name(ben, "Ben"); client.name(cai, "Cai")
        val family = client.circle(ana, ben)
        // Cai is invited but has not accepted: not a circle-mate yet.
        client.send("/v1/circles/$family/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(cai.accountId))

        assertEquals(mapOf(ana.accountId to "Ana", ben.accountId to "Ben"), client.people(ana))
        assertEquals(mapOf(ana.accountId to "Ana", ben.accountId to "Ben"), client.people(ben))
        assertEquals(mapOf(cai.accountId to "Cai"), client.people(cai), "an invitee sees only their own name")
        val body = client.get("/v1/people") { auth(ben) }.bodyAsText()
        assertFalse(body.contains("@example.com"), "no email is ever a name")

        // Ben leaves: from then on neither sees the other's name.
        val left = client.post("/v1/circles/$family/leave") { auth(ben); header("Idempotency-Key", UUID.randomUUID().toString()) }
        assertEquals(HttpStatusCode.OK, left.status, left.bodyAsText())
        assertEquals(mapOf(ana.accountId to "Ana"), client.people(ana))
        assertEquals(mapOf(ben.accountId to "Ben"), client.people(ben))
    }

    @Test
    fun theExportCarriesTheName_andDeletionRemovesIt() = TestInfra.app(backend) {
        val dee = signIn(client, "dee")
        client.name(dee, "Dee Sentinel Name")
        assertTrue(client.get("/v1/account/export") { auth(dee) }.bodyAsText().contains("Dee Sentinel Name"))
        backend.db.transaction { tx -> tx.execute("DELETE FROM accounts WHERE id = ?", UUID.fromString(dee.accountId)) }
        val left = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM accounts WHERE display_name = ?", "Dee Sentinel Name") { it.getInt(1) } }
        assertEquals(0, left)
    }

    @Test
    fun theSharedRule_isTheSameOnPhoneAndServer() {
        assertEquals("Ammi Jaan", DisplayNames.normalize(" Ammi\t Jaan "))
        assertNull(DisplayNames.normalize(""))
        assertThrows(IllegalArgumentException::class.java) { DisplayNames.normalize("A⁦B") }
        assertEquals("عائشہ", DisplayNames.normalize("عائشہ"), "names in other scripts are welcome")
    }

    @Test
    fun whoeverConfirmsAJoinerSeesWhoTheyAre_andNobodyElseDoes() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben"); val cai = signIn(client, "cai")
        client.name(ana, "Ana"); client.name(ben, "Ben"); client.name(cai, "Cai")
        val family = client.circle(ana, ben)
        // A link, not a targeted invitation: whoever uses it waits to be confirmed.
        val link = client.send("/v1/circles/$family/invitations", ana, CreateInvitationRequest.serializer(), CreateInvitationRequest(null))
            .parse(CreateInvitationResponse.serializer())
        assertEquals(HttpStatusCode.OK, client.send("/v1/invitations/accept", cai, InvitationTokenRequest.serializer(), InvitationTokenRequest(link.token)).status)

        assertEquals("Cai", client.people(ana)[cai.accountId], "the owner is asked to confirm a person, not a code")
        assertNull(client.people(ben)[cai.accountId], "a member who cannot confirm sees nothing yet")
        assertEquals(mapOf(cai.accountId to "Cai"), client.people(cai), "and the person waiting sees nobody")
    }

    @Test
    fun anEmergencyContactSeesWhoAskedThem_untilTheySayNo() = TestInfra.app(backend) {
        val ana = signIn(client, "ana"); val ben = signIn(client, "ben")
        client.name(ana, "Ana"); client.name(ben, "Ben")
        val contact = UUID.randomUUID()
        fun io.ktor.client.request.HttpRequestBuilder.body(grant: SessionGrant, text: String) { auth(grant); contentType(ContentType.Application.Json); setBody(text) }
        val added = client.post("/v1/safety/contacts") { body(ana, """{"contactId":"$contact","displayName":"Brother","accountId":"${ben.accountId}"}""") }
        assertEquals(HttpStatusCode.Created, added.status, added.bodyAsText())
        assertNull(client.people(ben)[ana.accountId], "being written down tells nobody anything")

        assertEquals(HttpStatusCode.OK, client.post("/v1/safety/contacts/$contact/verify") { body(ana, "{}") }.status)
        assertEquals("Ana", client.people(ben)[ana.accountId], "they are asked by somebody, so they see by whom")
        assertNull(client.people(ana)[ben.accountId], "it says nothing about the person asked")

        client.post("/v1/safety/contacts/$contact/answer") { body(ben, """{"ownerId":"${ana.accountId}","accept":true}""") }
        assertEquals("Ana", client.people(ben)[ana.accountId])
        client.post("/v1/safety/contacts/$contact/answer") { body(ben, """{"ownerId":"${ana.accountId}","accept":false}""") }
        assertNull(client.people(ben)[ana.accountId], "declined")
    }
}
