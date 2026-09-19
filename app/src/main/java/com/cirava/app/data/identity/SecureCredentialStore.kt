package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.Session
import java.time.Instant

/**
 * A [Session] together with the credentials that prove it (docs/adr/0033): the
 * rotating refresh token and the short-lived access token with its expiry. This is
 * the only type in the app that carries either secret, and both are [Secret]s so they
 * cannot be printed. [Session.expiresAt] is the refresh token's expiry — the session's
 * own lifetime; the access token's is separate and much shorter.
 */
data class StoredSession(
    val session: Session,
    /** The server's id for this session, so the device list can mark "this device". */
    val sessionId: String,
    val refreshToken: Secret,
    val accessToken: Secret,
    val accessExpiresAt: Instant
)

/**
 * Persists the session credential under device-bound protection.
 *
 * Contract: [read] returns null when nothing is stored, throws
 * [CredentialStoreException] when something is stored but cannot be trusted, and never
 * returns partially-decoded data. Callers treat any exception as "sign the user out",
 * never as "try to recover".
 */
interface SecureCredentialStore {
    suspend fun read(): StoredSession?
    suspend fun write(stored: StoredSession)
    suspend fun clear()
}

sealed class CredentialStoreException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    /** Stored bytes fail authentication or decoding: tampering, disk corruption, or a format change. */
    class Corrupt(cause: Throwable? = null) :
        CredentialStoreException("Stored credential failed integrity or decoding", cause)

    /** The protecting key no longer exists or was invalidated by the platform (e.g. lock screen removed). */
    class KeyUnavailable(cause: Throwable? = null) :
        CredentialStoreException("Credential protection key is unavailable", cause)
}
