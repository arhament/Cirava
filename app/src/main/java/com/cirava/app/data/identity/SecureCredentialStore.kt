package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.app.domain.identity.Session

/**
 * A [Session] together with the credential that proves it. This is the only type in
 * the app that carries the token, and the token is a [Secret] so it cannot be printed.
 */
data class StoredSession(
    val session: Session,
    val credential: Secret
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
