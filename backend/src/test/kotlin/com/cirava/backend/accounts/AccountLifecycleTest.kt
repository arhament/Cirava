package com.cirava.backend.accounts

import com.cirava.backend.Backend
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.testing.IdentityClient
import com.cirava.backend.testing.IdentityClient.auth
import com.cirava.backend.testing.IdentityClient.errorReason
import com.cirava.backend.testing.IdentityClient.parse
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.DeleteAccountResponse
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.WireReasons
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Deletion with a grace period, the lock state, and what a purge takes with it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountLifecycleTest {
    private val clock = MutableClock()
    private val sink = LocalSinkEmailProvider()
    private val backend: Backend = TestInfra.backend(clock, email = sink)
    private val json = IdentityClient.json

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(backend.db) }; sink.clear() }

    @AfterAll
    fun close() = backend.close()

    private suspend fun count(table: String, accountId: String): Long = backend.db.read { tx ->
        tx.queryOne("SELECT count(*) FROM $table WHERE account_id = ?", UUID.fromString(accountId)) { rs -> rs.getLong(1) }!!
    }

    @Test
    fun `requesting deletion signs out everywhere, waits seven days, then removes everything`() = TestInfra.app(backend) {
        val phone = IdentityClient.signIn(client, sink, "leaving@example.com", IdentityClient.device("device-test-phone", "Phone")).session
        val tablet = IdentityClient.signIn(client, sink, "leaving@example.com", IdentityClient.device("device-test-tablet", "Tablet")).session

        val requested = client.delete("/v1/account") { auth(phone) }
        assertEquals(HttpStatusCode.OK, requested.status, requested.bodyAsText())
        val scheduledFor = requested.parse(DeleteAccountResponse.serializer()).deletionScheduledFor
        assertEquals(clock.instant().plusSeconds(7L * 24 * 3600), scheduledFor)

        for (grant in listOf(phone, tablet)) {
            val r = client.get("/v1/account") { auth(grant) }
            assertEquals(HttpStatusCode.Unauthorized, r.status)
            assertEquals(WireReasons.SESSION_REVOKED, r.errorReason())
            val refresh = client.post("/v1/auth/refresh") { contentType(ContentType.Application.Json); setBody(json.encodeToString(RefreshRequest.serializer(), RefreshRequest(grant.refreshToken, grant.deviceId))) }
            assertEquals(HttpStatusCode.Unauthorized, refresh.status)
        }

        // Nothing is gone yet; the row waits.
        assertEquals(0, backend.accounts.purgeDueDeletions())
        assertEquals(2L, count("sessions", phone.accountId))

        clock.advance(7L * 24 * 3600 + 1)
        assertEquals(1, backend.accounts.purgeDueDeletions())
        for (table in listOf("sessions", "devices", "audit_events", "passkey_credentials")) {
            assertEquals(0L, count(table, phone.accountId), table)
        }
        assertEquals(0L, backend.db.read { tx -> tx.queryOne("SELECT count(*) FROM accounts") { rs -> rs.getLong(1) }!! })
        val events = backend.db.read { tx -> tx.query("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY created_at", phone.accountId) { rs -> rs.getString(1) } }
        // ADR 0051 (superseding part of 0033): nothing on the outbox names a deleted account — no announcement,
        // and its earlier events are gone with it.
        assertEquals(emptyList<String>(), events)

        // The address is free again, as a brand-new account.
        val fresh = IdentityClient.signIn(client, sink, "leaving@example.com")
        assertTrue(fresh.accountCreated)
    }

    @Test
    fun `signing in again inside the grace period cancels the deletion`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "undecided@example.com").session
        client.delete("/v1/account") { auth(grant) }
        clock.advance(3L * 24 * 3600)

        val back = IdentityClient.signIn(client, sink, "undecided@example.com")
        assertEquals(grant.accountId, back.session.accountId)
        assertEquals(false, back.accountCreated)
        val account = client.get("/v1/account") { auth(back.session) }.parse(AccountResponse.serializer())
        assertEquals("Active", account.state)
        assertEquals(null, account.deletionScheduledFor)
        val kinds = client.get("/v1/account/audit") { auth(back.session) }.parse(AuditResponse.serializer()).entries.map { it.kind }
        assertEquals(listOf("SignedIn", "DeletionCancelled", "DeletionRequested", "SessionsRevokedAll", "SignedIn", "AccountCreated"), kinds)
        clock.advance(10L * 24 * 3600)
        assertEquals(0, backend.accounts.purgeDueDeletions(), "a cancelled deletion never fires")
    }

    @Test
    fun `a locked account refuses sign-in and existing sessions alike`() = TestInfra.app(backend) {
        val grant = IdentityClient.signIn(client, sink, "locked@example.com").session
        backend.db.transaction { tx -> AccountRepository.lock(tx, UUID.fromString(grant.accountId), clock.instant(), "abuse-review") }

        val existing = client.get("/v1/account") { auth(grant) }
        assertEquals(HttpStatusCode.Unauthorized, existing.status)
        assertEquals(WireReasons.ACCOUNT_LOCKED, existing.errorReason())

        val started = IdentityClient.startEmail(client, "locked@example.com")
        val verify = IdentityClient.verifyEmail(client, started.challengeId, IdentityClient.lastCode(sink, "locked@example.com"))
        assertEquals(HttpStatusCode.Forbidden, verify.status)
        assertEquals(WireReasons.ACCOUNT_LOCKED, verify.errorReason())
        assertNotNull(backend.db.read { tx -> AccountRepository.get(tx, UUID.fromString(grant.accountId))?.lockedReason })
    }

    @Test
    fun `stale challenges are purged and personal data at rest is exactly what was promised`() = TestInfra.app(backend) {
        IdentityClient.startEmail(client, "stale@example.com")
        clock.advance(2 * 3600)
        assertEquals(1, backend.emailCodes.purgeExpired())
        val grant = IdentityClient.signIn(client, sink, "stale@example.com").session
        val columns = backend.db.read { tx ->
            tx.query("SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name IN ('accounts','devices','sessions','audit_events','passkey_credentials','email_challenges')") { rs -> rs.getString(1) + "." + rs.getString(2) }
        }
        for (forbidden in listOf("ip", "user_agent", "password", "phone", "location", "latitude", "longitude")) {
            assertTrue(columns.none { it.substringAfter('.').contains(forbidden) }, "no $forbidden column: $columns")
        }
        assertEquals(1L, count("sessions", grant.accountId))
    }
}
