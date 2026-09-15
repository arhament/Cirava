package com.cirava.app.domain.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class SessionPolicyTest {

    private val issued = Instant.parse("2026-09-15T10:00:00Z")
    private val expires = Instant.parse("2026-09-15T11:00:00Z")
    private val session = Session(
        accountId = AccountId("acct_1"),
        deviceId = DeviceId("dev_1"),
        method = AuthenticationMethod.Passkey,
        issuedAt = issued,
        expiresAt = expires
    )

    @Test
    fun `no stored session is Unauthenticated`() {
        assertEquals(SessionState.Unauthenticated, SessionPolicy.evaluate(null, issued))
    }

    @Test
    fun `before expiry is Authenticated`() {
        assertEquals(
            SessionState.Authenticated(session),
            SessionPolicy.evaluate(session, expires.minusSeconds(1))
        )
    }

    @Test
    fun `exactly at expiry is Expired`() {
        // The boundary is exclusive: a session is not live at the instant it expires.
        assertEquals(SessionState.Expired(session), SessionPolicy.evaluate(session, expires))
    }

    @Test
    fun `after expiry is Expired and still carries the session`() {
        val state = SessionPolicy.evaluate(session, expires.plusSeconds(3600))
        assertEquals(SessionState.Expired(session), state)
        // Expired keeps the session so the UI can say what expired, not just that something did.
        assertEquals(session, (state as SessionState.Expired).session)
    }

    @Test
    fun `clock set before issue still evaluates as Authenticated`() {
        // A wrong device clock must not lock the user out; the server is the real authority.
        assertEquals(
            SessionState.Authenticated(session),
            SessionPolicy.evaluate(session, issued.minusSeconds(86_400))
        )
    }

    @Test
    fun `a session cannot expire before it is issued`() {
        assertThrows(IllegalArgumentException::class.java) {
            Session(
                accountId = AccountId("acct_1"),
                deviceId = DeviceId("dev_1"),
                method = AuthenticationMethod.EmailCode,
                issuedAt = expires,
                expiresAt = issued
            )
        }
    }

    @Test
    fun `identifiers reject blank values`() {
        assertThrows(IllegalArgumentException::class.java) { AccountId("  ") }
        assertThrows(IllegalArgumentException::class.java) { DeviceId("") }
    }
}
