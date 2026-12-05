package com.cirava.backend.auth

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.sessions.DeviceKeys
import com.cirava.backend.sessions.SessionService
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorCode
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.WireHeaders
import com.cirava.contract.v1.WireReasons
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID

/**
 * The fixes for the final audit's findings (docs/security/refresh-token-fix-final-audit.md):
 * the device key that binds a session to its install (M1), the bounds on lost-answer
 * retries (M2), the remembered token history (M3) and the history entry for a refused
 * stale refresh (L1).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RefreshHardeningTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    /** An install's key, as the app makes it in the Android Keystore: EC P-256. */
    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun KeyPair.publicKeyText(): String = Base64.getEncoder().encodeToString(public.encoded)

    private fun KeyPair.sign(deviceId: String, token: String): String = Base64.getEncoder().encodeToString(
        Signature.getInstance("SHA256withECDSA").run { initSign(private); update(DeviceKeys.refreshMessage(deviceId, token)); sign() }
    )

    /** A refresh as the app sends it; [key] signs it and [offer] also sends its public half. */
    private suspend fun HttpClient.refresh(token: String, device: String, key: KeyPair? = null, offer: Boolean = false, proof: String? = null): HttpResponse =
        post("/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            (proof ?: key?.sign(device, token))?.let { header(WireHeaders.REFRESH_PROOF, it) }
            if (offer && key != null) header(WireHeaders.DEVICE_KEY, key.publicKeyText())
            setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(token, device)))
        }

    private suspend fun HttpClient.account(grant: SessionGrant) = get("/v1/account") { auth(grant) }

    private suspend fun row(sessionId: String): Pair<String?, String?> = backend.db.read { tx ->
        tx.queryOne("SELECT revoked_reason, device_public_key FROM sessions WHERE id = ?", UUID.fromString(sessionId)) { it.getString(1) to it.getString(2) }!!
    }

    private suspend fun keyed(client: HttpClient, email: String, key: KeyPair): SessionGrant =
        IdentityClient.signIn(client, sink, email, deviceKey = key.publicKeyText()).session

    // ---- M1: the device key ----------------------------------------------------------------------------------------------

    @Test
    fun `a session made with a device key refreshes only with a signature by that key`() = TestInfra.app(backend) {
        val key = newKey()
        val grant = keyed(client, "keyed@example.com", key)
        assertEquals(key.publicKeyText(), row(grant.sessionId).second)
        clock.advance(15 * 60)
        val next = client.refresh(grant.refreshToken, grant.deviceId, key, offer = true)
        assertEquals(HttpStatusCode.OK, next.status)
        val pair = next.parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(pair).status)
        assertEquals(HttpStatusCode.OK, client.refresh(pair.refreshToken, pair.deviceId, key).status, "the key alone, without offering it again, is enough")
    }

    @Test
    fun `a copied refresh token without the device key gets nothing and ends the session`() = TestInfra.app(backend) {
        val key = newKey()
        val grant = keyed(client, "stolen@example.com", key)
        // The copy has the token and the device id — everything the app stores outside the Keystore — but not the key.
        val copy = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, copy.status)
        assertEquals(WireReasons.SESSION_REVOKED, copy.errorReason())
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(grant.sessionId).first)
        val audit = client.get("/v1/account/audit") { auth(keyed(client, "stolen@example.com", newKey())) }.parse(AuditResponse.serializer())
        assertTrue(audit.entries.any { it.kind == "RefreshReuseDetected" })
    }

    @Test
    fun `a signature by another key, or a garbled one, is a copy too`() = TestInfra.app(backend) {
        val key = newKey()
        val a = keyed(client, "otherkey@example.com", key)
        val other = newKey()
        // The thief's own key, offered as well: a key offered for a session already bound changes nothing.
        val forged = client.refresh(a.refreshToken, a.deviceId, other, offer = true)
        assertEquals(HttpStatusCode.Unauthorized, forged.status)
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(a.sessionId).first)
        assertEquals(key.publicKeyText(), row(a.sessionId).second, "the bound key is never replaced")

        val b = keyed(client, "garbled@example.com", key)
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(b.refreshToken, b.deviceId, proof = "not-a-signature-at-all").status)
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(b.sessionId).first)

        // A signature over another token is no proof for this one.
        val c = keyed(client, "replayed@example.com", key)
        val wrongMessage = key.sign(c.deviceId, "some-other-refresh-token-value")
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(c.refreshToken, c.deviceId, proof = wrongMessage).status)
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(c.sessionId).first)
    }

    @Test
    fun `a lost answer is retried with the key, and the retired token without it is a copy`() = TestInfra.app(backend) {
        val key = newKey()
        val grant = keyed(client, "keylost@example.com", key)
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId, key).status) // answer lost
        clock.advance(20 * 60)
        val retry = client.refresh(grant.refreshToken, grant.deviceId, key)
        assertEquals(HttpStatusCode.OK, retry.status, "the install that holds the key is not signed out")
        assertNull(row(grant.sessionId).first)

        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId, key).status) // lost again
        clock.advance(20 * 60)
        val copy = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, copy.status, "a retired token cannot be retried by whoever lacks the key")
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(grant.sessionId).first)
    }

    @Test
    fun `a sign-in with a malformed device key is refused, and one without a key still works`() = TestInfra.app(backend) {
        val started = IdentityClient.startEmail(client, "badkey@example.com")
        val code = IdentityClient.lastCode(sink, "badkey@example.com")
        val notAKey = IdentityClient.verifyEmail(client, started.challengeId, code, deviceKey = Base64.getEncoder().encodeToString(ByteArray(91) { 7 }))
        assertEquals(HttpStatusCode.BadRequest, notAKey.status)
        assertEquals("ValidationFailed", notAKey.errorCode())
        // An RSA key is a key, but not the kind the app makes.
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertNull(DeviceKeys.parse(Base64.getEncoder().encodeToString(rsa.public.encoded)))

        // An app from before device keys sends none: its session is unbound and refreshes as it always did.
        val plain = IdentityClient.signIn(client, sink, "plain@example.com").session
        assertNull(row(plain.sessionId).second)
        assertEquals(HttpStatusCode.OK, client.refresh(plain.refreshToken, plain.deviceId).status)
    }

    @Test
    fun `a session from before device keys is bound on its first refresh that offers one`() = TestInfra.app(backend) {
        val plain = IdentityClient.signIn(client, sink, "upgrade@example.com").session
        val key = newKey()
        // The updated app offers its key with a signature by it.
        val first = client.refresh(plain.refreshToken, plain.deviceId, key, offer = true)
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(key.publicKeyText(), row(plain.sessionId).second)
        val pair = first.parse(RefreshResponse.serializer()).session
        // From now on the key is required.
        clock.advance(15 * 60)
        val unsigned = client.refresh(pair.refreshToken, pair.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, unsigned.status)
        assertEquals(SessionService.REASON_KEY_MISMATCH, row(plain.sessionId).first)
    }

    @Test
    fun `a key offered with a signature that does not verify binds nothing`() = TestInfra.app(backend) {
        val plain = IdentityClient.signIn(client, sink, "nobind@example.com").session
        val key = newKey()
        val r = client.refresh(plain.refreshToken, plain.deviceId, key, offer = true, proof = newKey().sign(plain.deviceId, plain.refreshToken))
        assertEquals(HttpStatusCode.OK, r.status, "an unbound session refreshes as before")
        assertNull(row(plain.sessionId).second)
    }

    // ---- M2: bounds on lost-answer retries ------------------------------------------------------------------------------

    @Test
    fun `lost-answer retries stop at the cap, and the one past it ends the session`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "capped@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status) // the rotation
        repeat(SessionService.MAX_REPLAYS) {
            clock.advance(60)
            assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status, "retry ${it + 1}")
        }
        clock.advance(60)
        val over = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, over.status)
        assertEquals(WireReasons.SESSION_REVOKED, over.errorReason())
        assertEquals(SessionService.REASON_REPLAY_LIMIT, row(grant.sessionId).first)
    }

    @Test
    fun `a confirmed rotation starts the retry count again`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "recount@example.com").session
        client.refresh(grant.refreshToken, grant.deviceId) // lost
        var pair: SessionGrant? = null
        repeat(SessionService.MAX_REPLAYS) { clock.advance(60); pair = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session }
        // The last retry's answer arrives: the install uses it and rotates on, as normal.
        assertEquals(HttpStatusCode.OK, client.account(pair!!).status)
        clock.advance(15 * 60)
        val next = client.refresh(pair!!.refreshToken, pair!!.deviceId).parse(RefreshResponse.serializer()).session
        repeat(5) { clock.advance(60); assertEquals(HttpStatusCode.OK, client.refresh(pair!!.refreshToken, pair!!.deviceId).status, "a fresh count") }
        assertNull(row(next.sessionId).first)
    }

    @Test
    fun `a retired token is never retried past its own expiry, however often it was retried`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "agedout@example.com").session
        // On its last day the first token is rotated, and the answer is lost.
        clock.advance(29L * 24 * 3600)
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
        // A retry on that day works, and issues a pair good for another 30 days…
        clock.advance(12L * 3600)
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
        // …but the retired token itself expired 30 days after it was issued; a retry does not extend it.
        clock.advance(13L * 3600)
        val late = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, late.status)
        assertEquals(WireReasons.SESSION_EXPIRED, late.errorReason())
        assertNull(row(grant.sessionId).first, "expired, not a copy: nothing is revoked")
    }

    @Test
    fun `a token retired before the expiry column existed is bounded by its rotation time`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "legacy@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status) // lost
        // As a row rotated by the previous backend looks: no retired-token expiry recorded.
        TestInfra.migratorConnection().use { c ->
            c.prepareStatement("UPDATE sessions SET previous_refresh_expires_at = NULL WHERE id = ?").use { it.setObject(1, UUID.fromString(grant.sessionId)); it.executeUpdate() }
        }
        clock.advance(31L * 24 * 3600)
        assertEquals(WireReasons.SESSION_EXPIRED, client.refresh(grant.refreshToken, grant.deviceId).errorReason())
    }

    // ---- M3: the token history ------------------------------------------------------------------------------------------

    @Test
    fun `every token the holder rotated away revokes when presented again`() = TestInfra.app(backend) {
        val first = IdentityClient.signIn(client, sink, "history@example.com").session
        val tokens = mutableListOf(first.refreshToken)
        var pair = first
        repeat(4) {
            clock.advance(15 * 60)
            pair = client.refresh(pair.refreshToken, pair.deviceId).parse(RefreshResponse.serializer()).session
            assertEquals(HttpStatusCode.OK, client.account(pair).status)
            tokens += pair.refreshToken
        }
        val count = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM retired_refresh_tokens WHERE session_id = ?", UUID.fromString(first.sessionId)) { it.getLong(1) } }
        assertEquals(3L, count, "the three before the one kept as the previous token")
        clock.advance(5 * 60)
        val old = client.refresh(tokens[1], first.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, old.status)
        assertEquals(WireReasons.SESSION_REVOKED, old.errorReason())
        assertEquals(SessionService.REASON_REFRESH_REUSE, row(first.sessionId).first)
        assertEquals(WireReasons.SESSION_REVOKED, client.account(pair).errorReason())
    }

    @Test
    fun `the token history is pruned once its entries would have expired anyway`() = TestInfra.app(backend) {
        val first = IdentityClient.signIn(client, sink, "pruned@example.com").session
        var pair = first
        repeat(3) { clock.advance(15 * 60); pair = client.refresh(pair.refreshToken, pair.deviceId).parse(RefreshResponse.serializer()).session; client.account(pair) }
        clock.advance(31L * 24 * 3600 - 3 * 15 * 60)
        // The session is still alive only because the holder keeps refreshing; the old entries go on the next rotation.
        backend.db.transaction { tx -> tx.execute("UPDATE sessions SET refresh_expires_at = ? WHERE id = ?", clock.instant().plusSeconds(3600), UUID.fromString(first.sessionId)) }
        pair = client.refresh(pair.refreshToken, pair.deviceId).parse(RefreshResponse.serializer()).session
        val left = backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM retired_refresh_tokens WHERE session_id = ?", UUID.fromString(first.sessionId)) { it.getLong(1) } }
        assertEquals(1L, left, "only the token this rotation retired is left; the older two are past the refresh lifetime")
        // A pruned token is simply unknown: refused, and nobody is signed out by it.
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(first.refreshToken, first.deviceId).status)
        assertNull(row(first.sessionId).first)
    }

    // ---- L1: a refused stale refresh is in the history ------------------------------------------------------------------

    @Test
    fun `a stale refresh inside the leeway is refused and appears in the security history`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "refused@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(next).status)
        clock.advance(20)
        assertEquals(HttpStatusCode.Conflict, client.refresh(grant.refreshToken, grant.deviceId).status)
        val audit = client.get("/v1/account/audit") { auth(next) }.parse(AuditResponse.serializer())
        val refused = audit.entries.filter { it.kind == "RefreshRefused" }
        assertEquals(1, refused.size)
        assertEquals("Test phone", refused.single().deviceName)
        assertFalse(audit.entries.any { it.kind == "RefreshReuseDetected" })
    }
}
