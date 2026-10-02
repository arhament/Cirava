package com.cirava.backend.auth

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.PasskeyAuthenticationOptionsRequest
import com.cirava.contract.v1.PasskeyAuthenticationOptionsResponse
import com.cirava.contract.v1.PasskeyAuthenticationRequest
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationRequest
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.PasskeyRenameRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SignInResponse
import com.cirava.contract.v1.WireReasons
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.data.AuthenticatorAssertionResponse
import com.webauthn4j.data.AuthenticatorAttestationResponse
import com.webauthn4j.data.PublicKeyCredential
import com.webauthn4j.data.PublicKeyCredentialCreationOptions
import com.webauthn4j.data.PublicKeyCredentialRequestOptions
import com.webauthn4j.data.client.Origin
import com.webauthn4j.test.authenticator.webauthn.NoneAttestationAuthenticator
import com.webauthn4j.test.authenticator.webauthn.WebAuthnAuthenticatorAdaptor
import com.webauthn4j.test.client.ClientPlatform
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.Base64

/**
 * The relying party against a real WebAuthn authenticator model (webauthn4j-test):
 * the ceremonies produce genuine attestation and assertion documents in the JSON
 * shape Android's Credential Manager returns, so what the server verifies here is
 * what it will verify from the phone once Digital Asset Links exist (11e).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PasskeyFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val converter = ObjectConverter()

    /** One authenticator per test, as a phone would hold one platform authenticator. */
    private lateinit var authenticator: ClientPlatform

    @BeforeEach
    fun clean() {
        runBlocking { TestInfra.clear(backend.db) }
        sink.clear()
        authenticator = ClientPlatform(Origin("http://localhost:8080"), WebAuthnAuthenticatorAdaptor(NoneAttestationAuthenticator()))
    }

    @AfterAll
    fun close() = backend.close()

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** The `PublicKeyCredential` JSON Credential Manager hands back after a create() ceremony. */
    private fun registrationJson(credential: PublicKeyCredential<AuthenticatorAttestationResponse, *>): String = buildJsonObject {
        put("id", kotlinx.serialization.json.JsonPrimitive(credential.id))
        put("rawId", kotlinx.serialization.json.JsonPrimitive(b64(credential.rawId!!)))
        put("type", kotlinx.serialization.json.JsonPrimitive("public-key"))
        put("response", buildJsonObject {
            put("clientDataJSON", kotlinx.serialization.json.JsonPrimitive(b64(credential.response!!.clientDataJSON)))
            put("attestationObject", kotlinx.serialization.json.JsonPrimitive(b64(credential.response!!.attestationObject)))
            put("transports", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("internal")) })
        })
        put("clientExtensionResults", JsonObject(emptyMap()))
    }.toString()

    private fun authenticationJson(credential: PublicKeyCredential<AuthenticatorAssertionResponse, *>): String = buildJsonObject {
        put("id", kotlinx.serialization.json.JsonPrimitive(credential.id))
        put("rawId", kotlinx.serialization.json.JsonPrimitive(b64(credential.rawId!!)))
        put("type", kotlinx.serialization.json.JsonPrimitive("public-key"))
        put("response", buildJsonObject {
            put("clientDataJSON", kotlinx.serialization.json.JsonPrimitive(b64(credential.response!!.clientDataJSON)))
            put("authenticatorData", kotlinx.serialization.json.JsonPrimitive(b64(credential.response!!.authenticatorData)))
            put("signature", kotlinx.serialization.json.JsonPrimitive(b64(credential.response!!.signature)))
            credential.response!!.userHandle?.let { put("userHandle", kotlinx.serialization.json.JsonPrimitive(b64(it))) }
        })
        put("clientExtensionResults", JsonObject(emptyMap()))
    }.toString()

    private suspend fun registrationOptions(client: HttpClient, grant: SessionGrant): PasskeyRegistrationOptionsResponse {
        val r = client.post("/v1/auth/passkeys/register/options") { auth(grant) }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(PasskeyRegistrationOptionsResponse.serializer())
    }

    private suspend fun register(client: HttpClient, grant: SessionGrant, name: String = "Xiaomi 14"): HttpResponse {
        val options = registrationOptions(client, grant)
        val creation = converter.jsonConverter.readValue(options.optionsJson, PublicKeyCredentialCreationOptions::class.java)!!
        val credential = authenticator.create(creation)
        return client.post("/v1/auth/passkeys/register") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(options.challengeId, registrationJson(credential), name)))
        }
    }

    private suspend fun authenticate(client: HttpClient, device: com.cirava.contract.v1.DeviceDescriptor = IdentityClient.device(), mutate: (String) -> String = { it }): HttpResponse {
        val o = client.post("/v1/auth/passkeys/authenticate/options") { contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyAuthenticationOptionsRequest.serializer(), PasskeyAuthenticationOptionsRequest(device))) }
        assertEquals(HttpStatusCode.OK, o.status, o.bodyAsText())
        val options = o.parse(PasskeyAuthenticationOptionsResponse.serializer())
        val request = converter.jsonConverter.readValue(options.optionsJson, PublicKeyCredentialRequestOptions::class.java)!!
        val assertion = authenticator.get(request)
        return client.post("/v1/auth/passkeys/authenticate") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyAuthenticationRequest.serializer(), PasskeyAuthenticationRequest(options.challengeId, mutate(authenticationJson(assertion)), device)))
        }
    }

    @Test
    fun `registration options are a WebAuthn creation document for the signed-in account`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "passkey@example.com").session
        val options = registrationOptions(client, grant)
        val doc = Json.parseToJsonElement(options.optionsJson).jsonObject
        assertEquals("localhost", doc["rp"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("Cirava Test", doc["rp"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("passkey@example.com", doc["user"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertNotNull(doc["challenge"]!!.jsonPrimitive.content)
        assertEquals("required", doc["authenticatorSelection"]!!.jsonObject["residentKey"]!!.jsonPrimitive.content)
        assertEquals("required", doc["authenticatorSelection"]!!.jsonObject["userVerification"]!!.jsonPrimitive.content)
        assertEquals("none", doc["attestation"]!!.jsonPrimitive.content)
        assertFalse(options.optionsJson.contains(grant.accountId), "the user handle is opaque bytes, never the account id in the clear")
    }

    @Test
    fun `a passkey is enrolled once, then signs in on its own and updates its counter`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "passkey@example.com").session
        val registered = register(client, grant)
        assertEquals(HttpStatusCode.Created, registered.status, registered.bodyAsText())
        val summary = registered.parse(PasskeyRegistrationResponse.serializer()).passkey
        assertEquals("Xiaomi 14", summary.name)

        val account = client.get("/v1/account") { auth(grant) }.parse(AccountResponse.serializer())
        assertEquals(listOf(summary.credentialId), account.passkeys.map { it.credentialId })

        // The same authenticator cannot enrol the same credential twice: the exclude list stops it before the ceremony.
        val options = registrationOptions(client, grant)
        val creation = converter.jsonConverter.readValue(options.optionsJson, PublicKeyCredentialCreationOptions::class.java)!!
        assertEquals(1, creation.excludeCredentials!!.size)

        val signedIn = authenticate(client, IdentityClient.device("device-test-0002", "New phone"))
        assertEquals(HttpStatusCode.OK, signedIn.status, signedIn.bodyAsText())
        val session = signedIn.parse(SignInResponse.serializer())
        assertEquals(grant.accountId, session.session.accountId)
        assertEquals("Passkey", session.session.method)
        assertFalse(session.accountCreated)
        assertNotEquals(grant.sessionId, session.session.sessionId)

        val again = authenticate(client)
        assertEquals(HttpStatusCode.OK, again.status)
        val after = client.get("/v1/account") { auth(session.session) }.parse(AccountResponse.serializer()).passkeys.single()
        assertNotNull(after.lastUsedAt)
        val count = backend.db.read { tx -> tx.queryOne("SELECT sign_count FROM passkey_credentials") { rs -> rs.getLong(1) } }!!
        assertTrue(count >= 2, "the signature counter advanced: $count")
    }

    @Test
    fun `a challenge is consumed by one ceremony and a stale or foreign one is refused`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "passkey@example.com").session
        assertEquals(HttpStatusCode.Created, register(client, grant).status)

        // Replay: the same assertion document under a fresh challenge id cannot match.
        val o1 = client.post("/v1/auth/passkeys/authenticate/options") { contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyAuthenticationOptionsRequest.serializer(), PasskeyAuthenticationOptionsRequest(IdentityClient.device()))) }
        val opt1 = o1.parse(PasskeyAuthenticationOptionsResponse.serializer())
        val assertion = authenticator.get(converter.jsonConverter.readValue(opt1.optionsJson, PublicKeyCredentialRequestOptions::class.java)!!)
        val body = json.encodeToString(PasskeyAuthenticationRequest.serializer(), PasskeyAuthenticationRequest(opt1.challengeId, authenticationJson(assertion), IdentityClient.device()))
        assertEquals(HttpStatusCode.OK, client.post("/v1/auth/passkeys/authenticate") { contentType(ContentType.Application.Json); setBody(body) }.status)
        val replay = client.post("/v1/auth/passkeys/authenticate") { contentType(ContentType.Application.Json); setBody(body) }
        assertEquals(HttpStatusCode.Unauthorized, replay.status)
        // A spent challenge now says so rather than "invalid" (docs/adr/0046): it is the one passkey
        // refusal with an obvious next step, and it discloses nothing — the caller supplied the id.
        assertEquals(WireReasons.PASSKEY_CHALLENGE_EXPIRED, replay.errorReason())

        // Expired challenge.
        val o2 = client.post("/v1/auth/passkeys/authenticate/options") { contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyAuthenticationOptionsRequest.serializer(), PasskeyAuthenticationOptionsRequest(IdentityClient.device()))) }
        val opt2 = o2.parse(PasskeyAuthenticationOptionsResponse.serializer())
        val a2 = authenticator.get(converter.jsonConverter.readValue(opt2.optionsJson, PublicKeyCredentialRequestOptions::class.java)!!)
        clock.advance(5 * 60 + 1)
        val late = client.post("/v1/auth/passkeys/authenticate") { contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyAuthenticationRequest.serializer(), PasskeyAuthenticationRequest(opt2.challengeId, authenticationJson(a2), IdentityClient.device()))) }
        assertEquals(HttpStatusCode.Unauthorized, late.status)
        assertEquals(WireReasons.PASSKEY_CHALLENGE_EXPIRED, late.errorReason())

        // A registration challenge cannot be spent on someone else's session.
        val otherGrant = IdentityClient.signIn(client, sink, "other@example.com").session
        val regOptions = registrationOptions(client, grant)
        val foreign = client.post("/v1/auth/passkeys/register") {
            auth(otherGrant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(regOptions.challengeId, "{}", "x")))
        }
        assertEquals(HttpStatusCode.BadRequest, foreign.status)
    }

    @Test
    fun `a tampered assertion, an unknown credential and a wrong origin are refused`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "passkey@example.com").session
        assertEquals(HttpStatusCode.Created, register(client, grant).status)

        val tampered = authenticate(client) { doc ->
            val obj = Json.parseToJsonElement(doc).jsonObject
            val response = obj["response"]!!.jsonObject
            val sig = response["signature"]!!.jsonPrimitive.content
            val flipped = sig.substring(0, sig.length - 2) + (if (sig.endsWith("AA")) "BB" else "AA")
            JsonObject(obj + ("response" to JsonObject(response + ("signature" to kotlinx.serialization.json.JsonPrimitive(flipped))))).toString()
        }
        assertEquals(HttpStatusCode.Unauthorized, tampered.status)
        assertEquals(WireReasons.PASSKEY_INVALID, tampered.errorReason())

        // A credential this server never registered (a second, unenrolled authenticator).
        authenticator = ClientPlatform(Origin("http://localhost:8080"), WebAuthnAuthenticatorAdaptor(NoneAttestationAuthenticator()))
        val strangerGrant = IdentityClient.signIn(client, sink, "stranger@example.com").session
        val enrolledElsewhere = register(client, strangerGrant)
        assertEquals(HttpStatusCode.Created, enrolledElsewhere.status)
        backend.db.transaction { tx -> tx.execute("DELETE FROM passkey_credentials WHERE account_id = ?", java.util.UUID.fromString(strangerGrant.accountId)) }
        val unknown = authenticate(client)
        assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        assertEquals(WireReasons.PASSKEY_UNKNOWN, unknown.errorReason())

        // Same authenticator, an origin the relying party does not accept.
        authenticator = ClientPlatform(Origin("https://evil.example"), WebAuthnAuthenticatorAdaptor(NoneAttestationAuthenticator()))
        val phished = register(client, grant)
        assertEquals(HttpStatusCode.BadRequest, phished.status)
        assertEquals(WireReasons.PASSKEY_INVALID, phished.errorReason())
    }

    @Test
    fun `passkeys can be renamed and removed by their owner only`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "passkey@example.com").session
        val id = register(client, grant).parse(PasskeyRegistrationResponse.serializer()).passkey.credentialId
        val other = IdentityClient.signIn(client, sink, "other@example.com").session

        assertEquals(HttpStatusCode.NotFound, client.put("/v1/passkeys/$id") { auth(other); contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyRenameRequest.serializer(), PasskeyRenameRequest("Stolen"))) }.status)
        assertEquals(HttpStatusCode.NoContent, client.put("/v1/passkeys/$id") { auth(grant); contentType(ContentType.Application.Json); setBody(json.encodeToString(PasskeyRenameRequest.serializer(), PasskeyRenameRequest("  My phone  "))) }.status)
        assertEquals("My phone", client.get("/v1/account") { auth(grant) }.parse(AccountResponse.serializer()).passkeys.single().name)

        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/passkeys/$id") { auth(other) }.status)
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/passkeys/$id") { auth(grant) }.status)
        assertTrue(client.get("/v1/account") { auth(grant) }.parse(AccountResponse.serializer()).passkeys.isEmpty())
        assertEquals(WireReasons.PASSKEY_UNKNOWN, authenticate(client).errorReason(), "a removed passkey no longer signs in")
    }

    @Test
    fun `asset links are served only when the signing certificates are configured`() {
        TestInfra.app(backend) { assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/assetlinks.json").status) }
        val configured = Backend(
            backend.config.copy(auth = backend.config.auth.copy(webAuthn = backend.config.auth.webAuthn.copy(androidCertSha256 = listOf("AA:BB:CC")))),
            TestInfra.openDb(), TestInfra.openRedis(), io.opentelemetry.api.OpenTelemetry.noop(), clock, sink
        )
        try {
            TestInfra.app(configured) {
                val r = client.get("/.well-known/assetlinks.json")
                assertEquals(HttpStatusCode.OK, r.status)
                val text = r.bodyAsText()
                assertTrue(text.contains("\"package_name\":\"com.cirava.app\"") && text.contains("AA:BB:CC") && text.contains("common.get_login_creds"), text)
            }
        } finally {
            configured.close()
        }
    }
}
