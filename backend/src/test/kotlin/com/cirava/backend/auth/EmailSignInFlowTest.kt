package com.cirava.backend.auth

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorCode
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.RevokeAllRequest
import com.cirava.contract.v1.RevokeAllResponse
import com.cirava.contract.v1.SessionsResponse
import com.cirava.contract.v1.WireReasons
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * Sign-in with an email code, over the real contract: account bootstrap, sessions,
 * refresh rotation with reuse detection, the device list, sign-out, and what every
 * failure looks like from the outside.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EmailSignInFlowTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    @Test
    fun `a verified email creates the account the first time and signs into it after`() = TestInfra.app(backend) {
        val first = IdentityClient.signIn(client, sink, "  Ana.Silva@Example.COM ")
        assertTrue(first.accountCreated)
        assertEquals("EmailCode", first.session.method)
        assertEquals("device-test-0001", first.session.deviceId)
        assertTrue(first.session.accessExpiresAt.isAfter(clock.instant()))
        assertTrue(first.session.refreshExpiresAt.isAfter(first.session.accessExpiresAt))
        assertNotEquals(first.session.accessToken, first.session.refreshToken)

        val second = IdentityClient.signIn(client, sink, "ana.silva@example.com", IdentityClient.device("device-test-0002", "Tablet"))
        assertFalse(second.accountCreated)
        assertEquals(first.session.accountId, second.session.accountId, "same address, same account, case and spaces ignored")
        assertNotEquals(first.session.sessionId, second.session.sessionId)

        val account = client.get("/v1/account") { auth(first.session) }
        assertEquals(HttpStatusCode.OK, account.status)
        val body = account.parse(AccountResponse.serializer())
        assertEquals("ana.silva@example.com", body.email)
        assertEquals("Active", body.state)
        assertNull(body.deletionScheduledFor)
        assertTrue(body.passkeys.isEmpty())
    }

    @Test
    fun `the start response never says whether an address is known`() = TestInfra.app(backend) {
        val unknown = IdentityClient.startEmail(client, "nobody@example.com")
        IdentityClient.signIn(client, sink, "known@example.com")
        val known = IdentityClient.startEmail(client, "known@example.com")
        assertEquals(unknown.codeLength, known.codeLength)
        assertEquals(unknown.expiresAt.epochSecond - clock.instant().epochSecond, known.expiresAt.epochSecond - clock.instant().epochSecond)
        // Neither the log-facing sink nor the response carries the code; only the mail body does.
        assertEquals(2, sink.messagesFor("known@example.com").size)
        assertFalse(sink.messagesFor("nobody@example.com").single().subject.contains(Regex("\\d{6}")))
    }

    @Test
    fun `codes are single-use, bound to the asking device, and attempt-limited`() = TestInfra.app(backend) {
        val email = "codes@example.com"
        val started = IdentityClient.startEmail(client, email)
        val code = IdentityClient.lastCode(sink, email)

        val otherDevice = IdentityClient.verifyEmail(client, started.challengeId, code, IdentityClient.device("device-test-9999"))
        assertEquals(HttpStatusCode.Unauthorized, otherDevice.status)
        assertEquals(WireReasons.CODE_INVALID, otherDevice.errorReason())

        repeat(3) { i ->
            val wrong = IdentityClient.verifyEmail(client, started.challengeId, if (code == "000000") "111111" else "000000")
            assertEquals(HttpStatusCode.Unauthorized, wrong.status, "attempt $i")
            assertEquals(WireReasons.CODE_INVALID, wrong.errorReason())
        }
        val fifth = IdentityClient.verifyEmail(client, started.challengeId, "999999")
        assertEquals(WireReasons.CHALLENGE_EXHAUSTED, fifth.errorReason(), "five wrong attempts burn the challenge")
        val right = IdentityClient.verifyEmail(client, started.challengeId, code)
        assertEquals(HttpStatusCode.Unauthorized, right.status, "even the right code no longer works")

        // A fresh code works exactly once.
        val again = IdentityClient.startEmail(client, email)
        val fresh = IdentityClient.lastCode(sink, email)
        assertEquals(HttpStatusCode.OK, IdentityClient.verifyEmail(client, again.challengeId, fresh).status)
        val replay = IdentityClient.verifyEmail(client, again.challengeId, fresh)
        assertEquals(HttpStatusCode.Unauthorized, replay.status)
        assertEquals(WireReasons.CODE_EXPIRED, replay.errorReason())
    }

    @Test
    fun `an expired code is refused and a new request retires the old one`() = TestInfra.app(backend) {
        val email = "expiry@example.com"
        val started = IdentityClient.startEmail(client, email)
        val code = IdentityClient.lastCode(sink, email)
        clock.advance(10 * 60 + 1)
        val late = IdentityClient.verifyEmail(client, started.challengeId, code)
        assertEquals(WireReasons.CODE_EXPIRED, late.errorReason())

        val first = IdentityClient.startEmail(client, email)
        val firstCode = IdentityClient.lastCode(sink, email)
        val second = IdentityClient.startEmail(client, email)
        val old = IdentityClient.verifyEmail(client, first.challengeId, firstCode)
        assertEquals(WireReasons.CODE_EXPIRED, old.errorReason(), "only the newest code for an address is live")
        assertEquals(HttpStatusCode.OK, IdentityClient.verifyEmail(client, second.challengeId, IdentityClient.lastCode(sink, email)).status)
    }

    @Test
    fun `malformed addresses and devices are refused before anything is sent`() = TestInfra.app(backend) {
        for (bad in listOf("", "not-an-email", "a@b", "spaces in@example.com", "x@" + "a".repeat(250) + ".com")) {
            val r = client.post("/v1/auth/email/start") { contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(bad, IdentityClient.device()))) }
            assertEquals(HttpStatusCode.BadRequest, r.status, bad)
        }
        val badDevice = client.post("/v1/auth/email/start") { contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest("ok@example.com", IdentityClient.device("short")))) }
        assertEquals(HttpStatusCode.BadRequest, badDevice.status)
        assertTrue(sink.messagesFor("ok@example.com").isEmpty())
    }

    @Test
    fun `refresh rotates the pair and a retired token is detected`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "refresh@example.com").session
        fun refreshBody(token: String, device: String = grant.deviceId) = json.encodeToString(RefreshRequest.serializer(), RefreshRequest(token, device))

        val rotated = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(refreshBody(grant.refreshToken)) }
        assertEquals(HttpStatusCode.OK, rotated.status)
        val next = rotated.parse(RefreshResponse.serializer()).session
        assertEquals(grant.sessionId, next.sessionId)
        assertNotEquals(grant.refreshToken, next.refreshToken)
        assertNotEquals(grant.accessToken, next.accessToken)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account") { auth(grant) }.status, "the old access token died with the rotation")
        assertEquals(HttpStatusCode.OK, client.get("/v1/account") { auth(next) }.status)

        // The new pair is in use, so the retired token is no lost-answer retry. Within the leeway it is a stale
        // caller: refused, with no new pair and nobody signed out (lost answers: RefreshRetryTest).
        clock.advance(30)
        val stale = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(refreshBody(grant.refreshToken)) }
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/account") { auth(next) }.status, "the pair in use survives")

        // Beyond the leeway the retired token means a copy exists: the whole session is revoked.
        clock.advance(120)
        val reuse = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(refreshBody(grant.refreshToken)) }
        assertEquals(HttpStatusCode.Unauthorized, reuse.status)
        assertEquals(WireReasons.SESSION_REVOKED, reuse.errorReason())
        val current = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(refreshBody(next.refreshToken)) }
        assertEquals(HttpStatusCode.Unauthorized, current.status, "the legitimate holder is signed out too, and told")
        assertEquals(WireReasons.SESSION_REVOKED, current.errorReason())
        assertEquals(WireReasons.SESSION_REVOKED, client.get("/v1/account") { auth(next) }.errorReason())

        val audit = client.get("/v1/account/audit") { auth(IdentityClient.signIn(client, sink, "refresh@example.com").session) }.parse(AuditResponse.serializer())
        assertTrue(audit.entries.any { it.kind == "RefreshReuseDetected" })
    }

    @Test
    fun `a refresh token presented by another device revokes the session`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "moved@example.com").session
        val moved = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(grant.refreshToken, "device-test-9999"))) }
        assertEquals(HttpStatusCode.Unauthorized, moved.status)
        assertEquals(WireReasons.SESSION_REVOKED, moved.errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account") { auth(grant) }.status)
    }

    @Test
    fun `an expired access token says so and an expired refresh token ends the session`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "clock@example.com").session
        clock.advance(15 * 60 + 1)
        val expired = client.get("/v1/account") { auth(grant) }
        assertEquals(HttpStatusCode.Unauthorized, expired.status)
        assertEquals(WireReasons.SESSION_EXPIRED, expired.errorReason())
        val refreshed = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(grant.refreshToken, grant.deviceId))) }
        assertEquals(HttpStatusCode.OK, refreshed.status, "the refresh token outlives the access token")
        val next = refreshed.parse(RefreshResponse.serializer()).session
        clock.advance(31L * 24 * 3600)
        val gone = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(next.refreshToken, grant.deviceId))) }
        assertEquals(WireReasons.SESSION_EXPIRED, gone.errorReason())
    }

    @Test
    fun `the device list shows every session, and revocation is per session or everywhere`() = TestInfra.app(backend) {
        val phone = IdentityClient.signIn(client, sink, "devices@example.com", IdentityClient.device("device-test-phone", "Phone")).session
        val tablet = IdentityClient.signIn(client, sink, "devices@example.com", IdentityClient.device("device-test-tablet", "Tablet")).session
        val laptop = IdentityClient.signIn(client, sink, "devices@example.com", IdentityClient.device("device-test-laptop", "Laptop")).session

        val list = client.get("/v1/sessions") { auth(phone) }.parse(SessionsResponse.serializer()).sessions
        assertEquals(setOf("Phone", "Tablet", "Laptop"), list.map { it.deviceName }.toSet())
        assertEquals(1, list.count { it.current })
        assertEquals(phone.sessionId, list.single { it.current }.sessionId)
        assertTrue(list.none { it.toString().contains("token", ignoreCase = true) }, "no secret is ever listed")

        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/sessions/${tablet.sessionId}") { auth(phone) }.status)
        assertEquals(WireReasons.SESSION_REVOKED, client.get("/v1/account") { auth(tablet) }.errorReason())
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/sessions/${tablet.sessionId}") { auth(phone) }.status, "already gone")

        val other = IdentityClient.signIn(client, sink, "someone-else@example.com").session
        assertEquals(HttpStatusCode.NotFound, client.delete("/v1/sessions/${laptop.sessionId}") { auth(other) }.status, "another account's session is invisible")
        assertEquals(HttpStatusCode.OK, client.get("/v1/account") { auth(laptop) }.status)

        val revoked = client.post("/v1/sessions/revoke-all") { auth(phone); contentType(ContentType.Application.Json); setBody(json.encodeToString(RevokeAllRequest.serializer(), RevokeAllRequest(keepCurrent = true))) }
        assertEquals(1, revoked.parse(RevokeAllResponse.serializer()).revoked)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account") { auth(laptop) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/account") { auth(phone) }.status)

        assertEquals(HttpStatusCode.NoContent, client.post("/v1/auth/logout") { auth(phone) }.status)
        assertEquals(WireReasons.SESSION_REVOKED, client.get("/v1/account") { auth(phone) }.errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/auth/logout") { auth(phone) }.status)
    }

    @Test
    fun `protected routes refuse missing, malformed and unknown bearer tokens`() = TestInfra.app(backend) {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account").status)
        assertEquals("Unauthorized", client.get("/v1/account").errorCode())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account") { header("Authorization", "Basic abc") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/account") { header("Authorization", "Bearer " + "x".repeat(43)) }.status)
        assertNull(client.get("/v1/account") { header("Authorization", "Bearer " + "x".repeat(43)) }.errorReason(), "an unknown token gets no reason")
    }

    @Test
    fun `the audit trail records the person's own security history and nothing else`() = TestInfra.app(backend) {
        val phone = IdentityClient.signIn(client, sink, "audit@example.com", IdentityClient.device("device-test-phone", "Phone")).session
        IdentityClient.signIn(client, sink, "audit@example.com", IdentityClient.device("device-test-tablet", "Tablet"))
        client.post("/v1/sessions/revoke-all") { auth(phone); contentType(ContentType.Application.Json); setBody(json.encodeToString(RevokeAllRequest.serializer(), RevokeAllRequest())) }
        val entries = client.get("/v1/account/audit") { auth(phone) }.parse(AuditResponse.serializer()).entries
        assertEquals(listOf("SessionsRevokedAll", "SignedIn", "SignedIn", "AccountCreated"), entries.map { it.kind })
        assertEquals(listOf("Phone", "Tablet", "Phone", "Phone"), entries.map { it.deviceName })
        assertEquals("EmailCode", entries.last().method)
        val text = client.get("/v1/account/audit") { auth(phone) }.bodyAsText()
        assertFalse(text.contains("@") || text.contains("127.0.0.1") || text.contains("localhost"), "no address of any kind: $text")
    }

    @Test
    fun `per-address sends are limited independently of the client limit`() = TestInfra.app(backend) {
        val email = "limited-" + java.util.UUID.randomUUID().toString().take(8) + "@example.com"
        repeat(3) { IdentityClient.startEmail(client, email) }
        val fourth = client.post("/v1/auth/email/start") { contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(email, IdentityClient.device()))) }
        assertEquals(HttpStatusCode.TooManyRequests, fourth.status)
        assertEquals(3, sink.messagesFor(email).size)
        // Another address from the same client is still served (the per-client limit is 10 per window).
        IdentityClient.startEmail(client, "other-" + java.util.UUID.randomUUID().toString().take(8) + "@example.com")
    }
}
