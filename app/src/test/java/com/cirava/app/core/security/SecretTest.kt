package com.cirava.app.core.security

import com.cirava.app.data.identity.StoredSession
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The guarantee that credential material cannot reach a log through any of the
 * ordinary channels: toString, string templates, or a data class that contains it.
 */
class SecretTest {

    private val token = "tok_9f8e7d6c5b4a3210-DO-NOT-LEAK"

    @Test
    fun `toString never reveals the value`() {
        val secret = Secret(token)
        assertEquals("Secret(***)", secret.toString())
        assertFalse("$secret".contains(token))
        assertFalse("prefix $secret suffix".contains(token))
    }

    @Test
    fun `expose is the only way to read the value`() {
        assertEquals(token, Secret(token).expose())
    }

    @Test
    fun `equality is by content, so a rotated token is a different secret`() {
        assertEquals(Secret(token), Secret(token))
        assertNotEquals(Secret(token), Secret("$token-rotated"))
        assertEquals(Secret(token).hashCode(), Secret(token).hashCode())
    }

    @Test
    fun `a stored session printed as a whole does not contain the token`() {
        // StoredSession is a data class; its generated toString would print every field.
        // This pins that the credential field is a Secret and therefore redacts itself.
        val stored = StoredSession(
            session = Session(
                accountId = AccountId("acct_1"),
                deviceId = DeviceId("dev_1"),
                method = AuthenticationMethod.Passkey,
                issuedAt = Instant.parse("2026-09-15T10:00:00Z"),
                expiresAt = Instant.parse("2026-09-15T11:00:00Z")
            ),
            sessionId = "sess_1",
            refreshToken = Secret(token),
            accessToken = Secret("access-" + token),
            accessExpiresAt = Instant.parse("2026-09-15T10:15:00Z")
        )
        val printed = stored.toString()
        assertFalse(printed.contains(token))
        assertTrue(printed.contains("Secret(***)"))
        assertTrue(printed.contains("acct_1"))
    }

    @Test
    fun `isEmpty reports an empty credential without exposing it`() {
        assertTrue(Secret("").isEmpty)
        assertFalse(Secret(token).isEmpty)
    }
}
