package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The plaintext layout under the encryption. Failure paths matter more than the
 * round-trip: every malformed input must surface as [CredentialStoreException.Corrupt]
 * so the repository fails closed instead of crashing or half-trusting the record.
 */
class StoredSessionCodecTest {

    private val stored = StoredSession(
        session = Session(
            accountId = AccountId("acct_42"),
            deviceId = DeviceId("dev_7"),
            method = AuthenticationMethod.EmailCode,
            issuedAt = Instant.parse("2026-09-15T10:00:00Z"),
            expiresAt = Instant.parse("2026-10-15T10:00:00Z")
        ),
        sessionId = "sess_42",
        refreshToken = Secret("tok_round_trip"),
        accessToken = Secret("access_round_trip"),
        accessExpiresAt = Instant.parse("2026-09-15T10:15:00Z")
    )

    @Test
    fun `round trip preserves every field`() {
        val decoded = StoredSessionCodec.decode(StoredSessionCodec.encode(stored))
        assertEquals(stored, decoded)
        assertEquals("tok_round_trip", decoded.refreshToken.expose())
        assertEquals("access_round_trip", decoded.accessToken.expose())
        assertEquals("sess_42", decoded.sessionId)
    }

    @Test
    fun `empty input is Corrupt`() {
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(ByteArray(0))
        }
    }

    @Test
    fun `truncated input is Corrupt`() {
        val bytes = StoredSessionCodec.encode(stored)
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(bytes.copyOf(bytes.size / 2))
        }
    }

    @Test
    fun `trailing bytes are Corrupt`() {
        val bytes = StoredSessionCodec.encode(stored) + byteArrayOf(0)
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(bytes)
        }
    }

    @Test
    fun `unknown version is Corrupt`() {
        val bytes = StoredSessionCodec.encode(stored).also { it[0] = 99 }
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(bytes)
        }
    }

    @Test
    fun `unknown authentication method ordinal is Corrupt`() {
        val bytes = StoredSessionCodec.encode(stored)
        // Layout: [version][UTF accountId][UTF deviceId][method byte]...
        val methodIndex = 1 + (2 + "acct_42".length) + (2 + "dev_7".length)
        bytes[methodIndex] = 100
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(bytes)
        }
    }

    @Test
    fun `an instant outside the representable range is Corrupt not a DateTimeException`() {
        val bytes = StoredSessionCodec.encode(stored)
        val methodIndex = 1 + (2 + "acct_42".length) + (2 + "dev_7".length)
        // The expiresAt long follows the method byte and the issuedAt long: write Long.MAX_VALUE seconds.
        val expiresIndex = methodIndex + 1 + 8
        for (i in 0 until 8) bytes[expiresIndex + i] = if (i == 0) 0x7F else 0xFF.toByte()
        assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(bytes)
        }
    }

    @Test
    fun `record that violates a domain invariant is Corrupt not a crash`() {
        val invalid = StoredSessionCodec.encode(stored)
        // Swap issuedAt and expiresAt by rewriting the two longs after the method byte.
        val longsStart = 1 + (2 + "acct_42".length) + (2 + "dev_7".length) + 1
        val issued = invalid.copyOfRange(longsStart, longsStart + 8)
        val expires = invalid.copyOfRange(longsStart + 8, longsStart + 16)
        expires.copyInto(invalid, longsStart)
        issued.copyInto(invalid, longsStart + 8)
        val thrown = assertThrows(CredentialStoreException.Corrupt::class.java) {
            StoredSessionCodec.decode(invalid)
        }
        assertTrue(thrown.cause is IllegalArgumentException)
    }
}
