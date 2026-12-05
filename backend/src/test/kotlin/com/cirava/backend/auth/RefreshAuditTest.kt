package com.cirava.backend.auth

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.WireReasons
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The cases the final audit of the lost-answer fix asked for
 * (docs/security/refresh-token-fix-final-audit.md): concurrent refreshes, repeated lost
 * answers, device mismatch, sessions that have ended, and a retired token that can never
 * yield credentials again once its successor has been used.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RefreshAuditTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun HttpClient.refresh(token: String, device: String): HttpResponse =
        post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(token, device))) }

    private suspend fun HttpClient.account(grant: SessionGrant) = get("/v1/account") { auth(grant) }

    private suspend fun revokedReason(sessionId: String): String? =
        backend.db.read { tx -> tx.queryOne("SELECT revoked_reason FROM sessions WHERE id = ?", UUID.fromString(sessionId)) { it.getString(1) } }

    @Test
    fun `concurrent refreshes with one token leave exactly one working pair and revoke nothing`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "parallel@example.com").session
        val answers = coroutineScope { (1..6).map { async { client.refresh(grant.refreshToken, grant.deviceId) } }.awaitAll() }
        assertTrue(answers.all { it.status == HttpStatusCode.OK }, answers.map { it.status }.toString())
        val pairs = answers.map { it.parse(RefreshResponse.serializer()).session }
        assertEquals(6, pairs.map { it.refreshToken }.toSet().size, "every answer is a distinct pair")
        val working = pairs.filter { client.account(it).status == HttpStatusCode.OK }
        assertEquals(1, working.size, "the session row holds one pair; the others are dead")
        assertEquals(null, revokedReason(grant.sessionId))
        // The pairs that lost the race are unknown, not "reuse": they sign nobody out.
        pairs.filter { it !== working.single() }.forEach { assertEquals(HttpStatusCode.Unauthorized, client.refresh(it.refreshToken, it.deviceId).status) }
        assertEquals(null, revokedReason(grant.sessionId))
        assertEquals(HttpStatusCode.OK, client.refresh(working.single().refreshToken, grant.deviceId).status)
    }

    @Test
    fun `five lost answers hours apart are each retried, and the token dies once its successor is used`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "flaky@example.com").session
        var last: SessionGrant? = null
        repeat(5) {
            clock.advance(3 * 3600)
            val r = client.refresh(grant.refreshToken, grant.deviceId)
            assertEquals(HttpStatusCode.OK, r.status, "retry ${it + 1}")
            last = r.parse(RefreshResponse.serializer()).session
        }
        assertEquals(HttpStatusCode.OK, client.account(last!!).status)
        clock.advance(5 * 60)
        val copy = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, copy.status)
        assertEquals(WireReasons.SESSION_REVOKED, copy.errorReason())
        assertEquals("refresh_reuse", revokedReason(grant.sessionId))
    }

    @Test
    fun `using the old access token after a lost answer does not confirm the new pair`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "oldaccess@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status) // answer lost
        assertEquals(HttpStatusCode.Unauthorized, client.account(grant).status, "the old access token died with the rotation")
        clock.advance(10 * 60)
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
    }

    @Test
    fun `a retired token from another device revokes even inside the leeway after its successor is used`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "moved2@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(next).status)
        clock.advance(10)
        val moved = client.refresh(grant.refreshToken, "device-test-8888")
        assertEquals(HttpStatusCode.Unauthorized, moved.status)
        assertEquals(WireReasons.SESSION_REVOKED, moved.errorReason())
        assertEquals("refresh_reuse", revokedReason(grant.sessionId))
    }

    @Test
    fun `once its successor is used a retired token never yields credentials again`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "never@example.com").session
        val second = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(second).status)
        clock.advance(10)
        assertEquals(HttpStatusCode.Conflict, client.refresh(grant.refreshToken, grant.deviceId).status)
        // The holder rotates on: the first token is now two generations old.
        clock.advance(15 * 60)
        val third = client.refresh(second.refreshToken, second.deviceId).parse(RefreshResponse.serializer()).session
        assertNotEquals(second.refreshToken, third.refreshToken)
        clock.advance(10)
        val r = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, r.status, "never a pair for the first token")
        // Two generations old, it is still remembered (retired_refresh_tokens, audit M3): presenting it is a copy, and the
        // session goes, with the pair its holder was using.
        assertEquals(WireReasons.SESSION_REVOKED, r.errorReason())
        assertEquals("refresh_reuse", revokedReason(grant.sessionId))
        assertEquals(WireReasons.SESSION_REVOKED, client.account(third).errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(third.refreshToken, third.deviceId).status)
    }

    @Test
    fun `a lost-answer retry is refused once the session was signed out`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "loggedout@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        // The phone never saw `next`; someone signs this session out from the device list on another phone.
        val other = IdentityClient.signIn(client, sink, "loggedout@example.com").session
        assertEquals(HttpStatusCode.NoContent, client.delete("/v1/sessions/${grant.sessionId}") { auth(other) }.status)
        clock.advance(5 * 60)
        val retry = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, retry.status)
        assertEquals(WireReasons.SESSION_REVOKED, retry.errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(next.refreshToken, next.deviceId).status)
    }

    @Test
    fun `a lost-answer retry is refused once the session expired`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "expired@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
        clock.advance(31L * 24 * 3600)
        val retry = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, retry.status)
        assertEquals(WireReasons.SESSION_EXPIRED, retry.errorReason())
    }

    @Test
    fun `a lost-answer retry is refused for a locked account and for one being deleted`() = TestInfra.app(backend) {
        val locked = IdentityClient.signIn(client, sink, "locked@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(locked.refreshToken, locked.deviceId).status)
        backend.db.transaction { tx -> tx.execute("UPDATE accounts SET state = 'locked' WHERE id = ?", UUID.fromString(locked.accountId)) }
        clock.advance(5 * 60)
        val r = client.refresh(locked.refreshToken, locked.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, r.status)
        assertEquals(WireReasons.ACCOUNT_LOCKED, r.errorReason())

        val leaving = IdentityClient.signIn(client, sink, "leaving@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(leaving.refreshToken, leaving.deviceId).status) // answer lost
        val other = IdentityClient.signIn(client, sink, "leaving@example.com").session
        assertTrue(client.delete("/v1/account") { auth(other) }.status.value in 200..299)
        clock.advance(5 * 60)
        val d = client.refresh(leaving.refreshToken, leaving.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, d.status)
        assertEquals(WireReasons.SESSION_REVOKED, d.errorReason())
    }

    @Test
    fun `a lost-answer retry leaves no reuse event in the person's security history`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "quiet@example.com").session
        client.refresh(grant.refreshToken, grant.deviceId)
        clock.advance(2 * 3600)
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        val audit = client.get("/v1/account/audit") { auth(next) }.parse(AuditResponse.serializer())
        assertTrue(audit.entries.none { it.kind == "RefreshReuseDetected" })
    }
}
