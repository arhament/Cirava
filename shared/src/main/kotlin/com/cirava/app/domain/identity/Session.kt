package com.cirava.app.domain.identity

import java.time.Instant

/**
 * What the app knows about its own signed-in session.
 *
 * This is the *description* of a session, safe to hold in UI state and to print. The
 * credential that proves it (the token) is deliberately not here — it lives only in
 * the secure store, wrapped in [com.cirava.app.core.security.Secret], and is read by
 * the one component that sends it to the server.
 */
data class Session(
    val accountId: AccountId,
    val deviceId: DeviceId,
    val method: AuthenticationMethod,
    val issuedAt: Instant,
    val expiresAt: Instant
) {
    init {
        require(expiresAt.isAfter(issuedAt)) { "Session must expire after it was issued" }
    }
}
