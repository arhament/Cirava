package com.cirava.app.domain.identity

import java.time.Instant

/**
 * Decides what a stored session means right now. Pure: takes the clock reading as a
 * parameter so every boundary can be tested without faking time globally.
 *
 * Expiry is evaluated against the device clock, which a user can set wrongly. That is
 * accepted: a session judged expired here only costs a fresh sign-in, while a session
 * judged live here is still independently validated by the server on first use. The
 * client is never the final authority on whether a session is valid.
 */
object SessionPolicy {

    fun evaluate(stored: Session?, now: Instant): SessionState = when {
        stored == null -> SessionState.Unauthenticated
        !now.isBefore(stored.expiresAt) -> SessionState.Expired(stored)
        else -> SessionState.Authenticated(stored)
    }
}
