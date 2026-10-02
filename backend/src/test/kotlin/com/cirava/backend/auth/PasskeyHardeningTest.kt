package com.cirava.backend.auth

import com.cirava.backend.Backend
import com.cirava.backend.api.passkeyConfiguration
import com.cirava.backend.infrastructure.BackendConfig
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
import com.cirava.contract.v1.PasskeyConfigurationProblems
import com.cirava.contract.v1.PasskeyConfigurationResponse
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationRequest
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.PasskeyRevokeAllResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.WireReasons
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.data.AuthenticatorAttestationResponse
import com.webauthn4j.data.PublicKeyCredential
import com.webauthn4j.data.PublicKeyCredentialCreationOptions
import com.webauthn4j.data.client.Origin
import com.webauthn4j.test.authenticator.webauthn.NoneAttestationAuthenticator
import com.webauthn4j.test.authenticator.webauthn.WebAuthnAuthenticatorAdaptor
import com.webauthn4j.test.client.ClientPlatform
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.Base64
import java.util.UUID

/**
 * The passkey corrections of Phase 17 Checkpoint B (docs/adr/0046) — each one a thing the audit found
 * rather than a thing that looked worth testing.
 *
 * `PasskeyFlowTest` already covers the ceremonies end to end. What is here is narrower: the
 * discoverable-credential flag that could have produced a credential nobody could ever find again, the
 * configuration endpoint that exists so a misconfigured relying party is legible instead of silent,
 * revoking every passkey at once, and the five-minute maintenance pass that was not running at all
 * unless the outbox happened to be enabled.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PasskeyHardeningTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json
    private val converter = ObjectConverter()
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

    private fun registrationJson(credential: PublicKeyCredential<AuthenticatorAttestationResponse, *>): String = buildJsonObject {
        put("id", JsonPrimitive(credential.id))
        put("rawId", JsonPrimitive(b64(credential.rawId!!)))
        put("type", JsonPrimitive("public-key"))
        put("response", buildJsonObject {
            put("clientDataJSON", JsonPrimitive(b64(credential.response!!.clientDataJSON)))
            put("attestationObject", JsonPrimitive(b64(credential.response!!.attestationObject)))
            put("transports", buildJsonArray { add(JsonPrimitive("internal")) })
        })
        put("clientExtensionResults", JsonObject(emptyMap()))
    }.toString()

    private suspend fun register(client: HttpClient, grant: SessionGrant, name: String): HttpResponse {
        val options = client.post("/v1/auth/passkeys/register/options") { auth(grant) }.parse(PasskeyRegistrationOptionsResponse.serializer())
        val creation = converter.jsonConverter.readValue(options.optionsJson, PublicKeyCredentialCreationOptions::class.java)!!
        val credential = authenticator.create(creation)
        return client.post("/v1/auth/passkeys/register") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(options.challengeId, registrationJson(credential), name)))
        }
    }

    private fun webAuthn(
        rpId: String = "cirava-abc123.a.run.app",
        origins: List<String> = listOf("https://cirava-abc123.a.run.app", "android:apk-key-hash:98ExUcMvGK1eUKFejRVshOpuN8-IAlu8WXShJUheoGk"),
        certs: List<String> = listOf("F7:C1:31:51:C3:2F:18:AD:5E:50:A1:5E:8D:15:6C:84:EA:6E:37:CF:88:02:5B:BC:59:74:A1:25:48:5E:A0:69")
    ) = BackendConfig.WebAuthn(rpId = rpId, rpName = "Cirava", origins = origins, androidPackage = "com.cirava.app", androidCertSha256 = certs)

    // ---- discoverable credentials ---------------------------------------------------------------

    @Test
    fun `registration options ask for a discoverable credential in both the modern and the legacy field`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "resident@example.com").session
        val options = client.post("/v1/auth/passkeys/register/options") { auth(grant) }.parse(PasskeyRegistrationOptionsResponse.serializer())
        val selection = Json.parseToJsonElement(options.optionsJson).jsonObject["authenticatorSelection"]!!.jsonObject

        assertEquals("required", selection["residentKey"]!!.jsonPrimitive.content)
        // The correction. webauthn4j left the WebAuthn Level-1 boolean `false` beside
        // `residentKey: required`, and a client reading the old field could have created a
        // NON-discoverable credential — which `authenticate/options`, sending `allowCredentials: []`,
        // could then never find. A passkey that enrols and cannot sign in looks exactly like "passkeys
        // don't work" while every check passes, so this assertion is the difference between a working
        // flow and an unfalsifiable bug (docs/adr/0046).
        assertEquals(
            "true", selection["requireResidentKey"]!!.jsonPrimitive.content,
            "requireResidentKey must agree with residentKey=required"
        )
        assertEquals("required", selection["userVerification"]!!.jsonPrimitive.content)
    }

    @Test
    fun `authentication options are a discoverable-credential request with no credential list`() = TestInfra.app(backend) {
        val o = client.post("/v1/auth/passkeys/authenticate/options") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyAuthenticationOptionsRequest.serializer(), PasskeyAuthenticationOptionsRequest(IdentityClient.device())))
        }
        val doc = Json.parseToJsonElement(o.parse(PasskeyAuthenticationOptionsResponse.serializer()).optionsJson).jsonObject
        // Empty on purpose: the authenticator finds the credential, so the server never has to say which
        // accounts exist. A populated allowCredentials here would be a credential-enumeration oracle.
        assertEquals("[]", doc["allowCredentials"]!!.toString())
        assertEquals("required", doc["userVerification"]!!.jsonPrimitive.content)
    }

    // ---- the challenge ---------------------------------------------------------------------------

    @Test
    fun `an expired challenge says so, and one that never existed does not`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "expiry@example.com").session

        // Expired: the ceremony took too long, and starting again is the whole fix. Worth its own reason
        // because it is the only passkey refusal with an obvious next step.
        val stale = client.post("/v1/auth/passkeys/register/options") { auth(grant) }.parse(PasskeyRegistrationOptionsResponse.serializer())
        clock.advance(5 * 60 + 1)
        val late = client.post("/v1/auth/passkeys/register") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(stale.challengeId, "{}", "x")))
        }
        assertEquals(WireReasons.PASSKEY_CHALLENGE_EXPIRED, late.errorReason())

        // A challenge id that was never issued is not "expired": somebody is guessing, and learns nothing.
        val guessed = client.post("/v1/auth/passkeys/register") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(UUID.randomUUID().toString(), "{}", "x")))
        }
        assertEquals(WireReasons.PASSKEY_INVALID, guessed.errorReason())
    }

    @Test
    fun `a challenge is burned even when the response that follows is rubbish`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "burn@example.com").session
        val options = client.post("/v1/auth/passkeys/register/options") { auth(grant) }.parse(PasskeyRegistrationOptionsResponse.serializer())

        client.post("/v1/auth/passkeys/register") {
            auth(grant); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(options.challengeId, "{}", "x")))
        }
        val consumed = backend.db.read { tx ->
            tx.queryOne("SELECT consumed_at FROM webauthn_challenges WHERE id = ?", UUID.fromString(options.challengeId)) { rs -> rs.getTimestamp(1) }
        }
        // Burn-before-validate. A failed attempt must not leave a live challenge for a second try,
        // because "keep trying until the signature checks out" is the attack that ordering exists to stop.
        assertNotNull(consumed, "a challenge survived a failed ceremony")
    }

    // ---- revoke every passkey --------------------------------------------------------------------

    @Test
    fun `revoking every passkey removes them all and names them, so the phone can tell its password manager`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "revoke@example.com").session
        val first = register(client, grant, "Phone").parse(PasskeyRegistrationResponse.serializer()).passkey.credentialId
        // A second authenticator, as a second device would be.
        authenticator = ClientPlatform(Origin("http://localhost:8080"), WebAuthnAuthenticatorAdaptor(NoneAttestationAuthenticator()))
        val second = register(client, grant, "Tablet").parse(PasskeyRegistrationResponse.serializer()).passkey.credentialId

        val revoked = client.post("/v1/passkeys/revoke-all") { auth(grant) }
        assertEquals(HttpStatusCode.OK, revoked.status, revoked.bodyAsText())
        // The ids are the whole point of the response: after this call there is nothing left on the
        // server to ask for, and the credential provider still holds both until it is told otherwise.
        assertEquals(setOf(first, second), revoked.parse(PasskeyRevokeAllResponse.serializer()).removedCredentialIds.toSet())
        assertTrue(client.get("/v1/account") { auth(grant) }.parse(AccountResponse.serializer()).passkeys.isEmpty())

        // Idempotent: a second call is an empty list, not an error.
        val again = client.post("/v1/passkeys/revoke-all") { auth(grant) }
        assertEquals(HttpStatusCode.OK, again.status)
        assertTrue(again.parse(PasskeyRevokeAllResponse.serializer()).removedCredentialIds.isEmpty())
    }

    @Test
    fun `revoking every passkey touches nobody else's`() = TestInfra.app(backend) {
        val mine = IdentityClient.signIn(client, sink, "mine@example.com").session
        register(client, mine, "Mine")
        authenticator = ClientPlatform(Origin("http://localhost:8080"), WebAuthnAuthenticatorAdaptor(NoneAttestationAuthenticator()))
        val theirs = IdentityClient.signIn(client, sink, "theirs@example.com").session
        register(client, theirs, "Theirs")

        client.post("/v1/passkeys/revoke-all") { auth(mine) }
        assertTrue(client.get("/v1/account") { auth(mine) }.parse(AccountResponse.serializer()).passkeys.isEmpty())
        assertEquals(1, client.get("/v1/account") { auth(theirs) }.parse(AccountResponse.serializer()).passkeys.size)
    }

    // ---- the configuration endpoint --------------------------------------------------------------

    @Test
    fun `the configuration endpoint needs no session, because the sign-in screen is where it is needed`() = TestInfra.app(backend) {
        val r = client.get("/v1/auth/passkeys/configuration")
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        // Every field is already public: the rp id is in every options document this server hands any
        // caller, and the package and fingerprints are what asset links exist to publish.
        assertEquals("localhost", r.parse(PasskeyConfigurationResponse.serializer()).rpId)
    }

    @Test
    fun `the configuration endpoint reports exactly what was wrong with this project's own backend`() {
        // The observed state of the LAN backend on 2026-09-28: rpId=localhost, an http origin, no
        // android origin, no fingerprint. All four at once, because they were all true at once.
        val broken = passkeyConfiguration(webAuthn(rpId = "localhost", origins = listOf("http://localhost:8080"), certs = emptyList()))
        assertFalse(broken.rpIsUsable)
        assertFalse(broken.assetLinksPublished)
        assertEquals(
            setOf(
                PasskeyConfigurationProblems.RP_ID_NOT_A_PUBLIC_HOST,
                PasskeyConfigurationProblems.ORIGIN_NOT_HTTPS,
                PasskeyConfigurationProblems.NO_ANDROID_ORIGIN,
                PasskeyConfigurationProblems.NO_CERTIFICATE_FINGERPRINT
            ),
            broken.problems.toSet()
        )
    }

    @Test
    fun `a correctly configured relying party reports no problems, and publishes what a build must match`() {
        val good = passkeyConfiguration(webAuthn())
        assertTrue(good.problems.isEmpty(), good.problems.toString())
        assertTrue(good.rpIsUsable)
        assertTrue(good.assetLinksPublished)
        assertEquals(1, good.androidOriginCount)
        // Listed rather than counted: the one check only the app can make is comparing its own signing
        // certificate against these, and a count cannot answer that.
        assertEquals(1, good.certificateFingerprints.size)
        // And the android origin stays out of the web list, which is what a client renders.
        assertEquals(listOf("https://cirava-abc123.a.run.app"), good.webOrigins)
    }

    @Test
    fun `an rp id with a scheme, a port or nothing at all is refused`() {
        // A credential provider fetches https://<rpId>/.well-known/assetlinks.json. None of these can be.
        listOf("https://cirava.example", "cirava.example:8080", "").forEach { bad ->
            assertFalse(passkeyConfiguration(webAuthn(rpId = bad)).rpIsUsable, "'$bad' was accepted as a relying-party id")
        }
    }

    // ---- the maintenance pass --------------------------------------------------------------------

    @Test
    fun `the five-minute maintenance pass runs with the outbox disabled`() {
        // The regression this exists for: `startMaintenance` used to be inside
        // `if (config.outbox.enabled)`. Every test in this repository runs with the outbox off by
        // default, so nothing ever noticed that expired WebAuthn challenges were not purged, planner
        // reminders were not sent, and the pass that makes the server notice a missed check-in did not
        // run (docs/adr/0046).
        assertFalse(backend.config.outbox.enabled, "this test is only meaningful with the outbox off")

        val expired = UUID.randomUUID()
        val live = UUID.randomUUID()
        runBlocking {
            TestInfra.clear(backend.db)
            backend.db.transaction { tx ->
                val now = clock.instant()
                // Older than the one-hour grace `purgeExpiredChallenges` allows.
                val old = now.minusSeconds(4 * 3600)
                tx.execute(
                    "INSERT INTO webauthn_challenges (id, kind, account_id, challenge, device_id, created_at, expires_at) VALUES (?, 'authentication', NULL, ?, ?, ?, ?)",
                    expired, ByteArray(32), "device-test-0001", old, old
                )
                tx.execute(
                    "INSERT INTO webauthn_challenges (id, kind, account_id, challenge, device_id, created_at, expires_at) VALUES (?, 'authentication', NULL, ?, ?, ?, ?)",
                    live, ByteArray(32), "device-test-0001", now, now.plusSeconds(300)
                )
            }
        }

        TestInfra.app(backend) {
            // Ktor's test host starts the application lazily, so a test that only reads the database
            // never runs the module at all. One request forces start-up — without it this test passes
            // or fails for a reason that has nothing to do with the maintenance pass.
            client.get("/health/live")

            // The first pass runs immediately and only then delays, so a short poll is enough — and a
            // poll rather than a sleep, so a slow machine does not turn this into a flake.
            var survived = true
            repeat(100) {
                survived = backend.db.read { tx -> tx.queryOne("SELECT 1 FROM webauthn_challenges WHERE id = ?", expired) { 1 } } != null
                if (!survived) return@repeat
                delay(50)
            }
            assertFalse(survived, "an expired challenge survived: the maintenance pass did not run")
            // And the pass is a purge, not a truncate: a challenge somebody is in the middle of using
            // must still be there.
            assertNotNull(
                backend.db.read { tx -> tx.queryOne("SELECT 1 FROM webauthn_challenges WHERE id = ?", live) { 1 } },
                "a live challenge was purged"
            )
        }
    }
}
