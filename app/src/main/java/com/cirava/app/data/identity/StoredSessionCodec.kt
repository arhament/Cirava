package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.DateTimeException
import java.time.Instant

/**
 * Plaintext serialisation of a [StoredSession], applied *before* encryption.
 *
 * A hand-rolled, versioned binary layout rather than a serialisation library: the
 * payload is one small record, the format must be stable across app updates, and every
 * decode failure has to be reported as [CredentialStoreException.Corrupt] rather than
 * as a library-specific exception the caller might mishandle.
 */
internal object StoredSessionCodec {

    /** Version 2 (Phase 11c) carries the session id, both tokens and the access expiry. Version 1 never held a real session. */
    private const val VERSION: Byte = 2

    fun encode(stored: StoredSession): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeUTF(stored.session.accountId.value)
            out.writeUTF(stored.session.deviceId.value)
            out.writeByte(stored.session.method.ordinal)
            out.writeLong(stored.session.issuedAt.epochSecond)
            out.writeLong(stored.session.expiresAt.epochSecond)
            out.writeUTF(stored.sessionId)
            out.writeUTF(stored.refreshToken.expose())
            out.writeUTF(stored.accessToken.expose())
            out.writeLong(stored.accessExpiresAt.epochSecond)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): StoredSession = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION) {
                throw CredentialStoreException.Corrupt(
                    IllegalStateException("Unsupported stored session version $version")
                )
            }
            val accountId = AccountId(input.readUTF())
            val deviceId = DeviceId(input.readUTF())
            val method = AuthenticationMethod.entries.getOrNull(input.readByte().toInt())
                ?: throw CredentialStoreException.Corrupt(
                    IllegalStateException("Unknown authentication method ordinal")
                )
            val issuedAt = Instant.ofEpochSecond(input.readLong())
            val expiresAt = Instant.ofEpochSecond(input.readLong())
            val sessionId = input.readUTF()
            val refreshToken = Secret(input.readUTF())
            val accessToken = Secret(input.readUTF())
            val accessExpiresAt = Instant.ofEpochSecond(input.readLong())
            if (input.read() != -1) {
                throw CredentialStoreException.Corrupt(
                    IllegalStateException("Trailing bytes after stored session")
                )
            }
            if (sessionId.isBlank() || refreshToken.isEmpty || accessToken.isEmpty) {
                throw CredentialStoreException.Corrupt(IllegalStateException("Stored session is missing its credentials"))
            }
            StoredSession(
                session = Session(accountId, deviceId, method, issuedAt, expiresAt),
                sessionId = sessionId,
                refreshToken = refreshToken,
                accessToken = accessToken,
                accessExpiresAt = accessExpiresAt
            )
        }
    } catch (e: CredentialStoreException) {
        throw e
    } catch (e: EOFException) {
        throw CredentialStoreException.Corrupt(e)
    } catch (e: UTFDataFormatException) {
        throw CredentialStoreException.Corrupt(e)
    } catch (e: IOException) {
        throw CredentialStoreException.Corrupt(e)
    } catch (e: IllegalArgumentException) {
        // Domain invariants (blank ids, expiry before issue) — stored data is not trustworthy.
        throw CredentialStoreException.Corrupt(e)
    } catch (e: DateTimeException) {
        // An instant outside the representable range: not a record this codec wrote.
        throw CredentialStoreException.Corrupt(e)
    }
}
