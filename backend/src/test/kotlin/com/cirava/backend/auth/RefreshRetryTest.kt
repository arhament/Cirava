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
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * A refresh whose answer never reached the phone (docs/security/2026-12-refresh-reuse-signout.md).
 *
 * The server rotates and commits; the answer is lost to a timeout, a dropped network, a
 * caller that stopped waiting, or the process being killed. The phone still holds the
 * token it sent and, when it next needs access, presents it again — minutes or hours
 * later, not within a minute. That is the one install doing what it should, and it must
 * not be signed out. A retired token presented *after* the new pair has been used is still
 * evidence of a copy, and still revokes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RefreshRetryTest {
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

    @Test
    fun `a refresh whose answer was lost can be retried long after, and the phone stays signed in`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "lost@example.com").session
        clock.advance(15 * 60 + 1)

        // The server rotates; the answer never arrives.
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)

        // The phone sleeps, wakes on its next job, and presents the only token it has.
        clock.advance(20 * 60)
        val retry = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.OK, retry.status, "a lost answer is not a stolen token")
        val next = retry.parse(RefreshResponse.serializer()).session
        assertEquals(grant.sessionId, next.sessionId)
        assertEquals(HttpStatusCode.OK, client.account(next).status)

        val audit = client.get("/v1/account/audit") { auth(next) }.parse(AuditResponse.serializer())
        assertTrue(audit.entries.none { it.kind == "RefreshReuseDetected" })
    }

    @Test
    fun `answers lost twice in a row can still be retried with the original token`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "twice@example.com").session
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
        clock.advance(10)
        assertEquals(HttpStatusCode.OK, client.refresh(grant.refreshToken, grant.deviceId).status)
        clock.advance(10 * 60)
        val third = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.OK, third.status)
        assertEquals(HttpStatusCode.OK, client.account(third.parse(RefreshResponse.serializer()).session).status)
    }

    @Test
    fun `a retired token presented after the new pair was used is still reuse, and revokes`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "copied@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(next).status, "the new pair reached its holder")

        clock.advance(5 * 60)
        val copy = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, copy.status)
        assertEquals(WireReasons.SESSION_REVOKED, copy.errorReason())
        assertEquals(WireReasons.SESSION_REVOKED, client.account(next).errorReason(), "the whole session goes")
        val audit = client.get("/v1/account/audit") { auth(IdentityClient.signIn(client, sink, "copied@example.com").session) }.parse(AuditResponse.serializer())
        assertTrue(audit.entries.any { it.kind == "RefreshReuseDetected" })
    }

    @Test
    fun `a pair rotated by a refresh with the new token confirms it too`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "chain@example.com").session
        val second = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        clock.advance(15 * 60)
        val third = client.refresh(second.refreshToken, second.deviceId)
        assertEquals(HttpStatusCode.OK, third.status)
        // The second is the retired one and its successor has not been used yet: a lost answer.
        clock.advance(5 * 60)
        val retried = client.refresh(second.refreshToken, second.deviceId)
        assertEquals(HttpStatusCode.OK, retried.status)
        // The first token is two rotations old: nobody legitimate holds it, and presenting it is a copy (audit M3).
        val stale = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Unauthorized, stale.status)
        assertEquals(WireReasons.SESSION_REVOKED, stale.errorReason())
        assertEquals(WireReasons.SESSION_REVOKED, client.account(retried.parse(RefreshResponse.serializer()).session).errorReason())
    }

    @Test
    fun `a stale retry inside the leeway after the new pair is in use is refused without signing anyone out`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "race@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        assertEquals(HttpStatusCode.OK, client.account(next).status)

        clock.advance(20)
        val stale = client.refresh(grant.refreshToken, grant.deviceId)
        assertEquals(HttpStatusCode.Conflict, stale.status, "no new pair for the old token, and no revocation")
        assertEquals(HttpStatusCode.OK, client.account(next).status, "the pair in use keeps working")
        assertEquals(HttpStatusCode.OK, client.refresh(next.refreshToken, next.deviceId).status)
    }

    @Test
    fun `a retired token from another device revokes even when its successor is unused`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "elsewhere@example.com").session
        val next = client.refresh(grant.refreshToken, grant.deviceId).parse(RefreshResponse.serializer()).session
        val moved = client.refresh(grant.refreshToken, "device-test-9999")
        assertEquals(HttpStatusCode.Unauthorized, moved.status)
        assertEquals(WireReasons.SESSION_REVOKED, moved.errorReason())
        assertEquals(HttpStatusCode.Unauthorized, client.refresh(next.refreshToken, next.deviceId).status)
    }
}
