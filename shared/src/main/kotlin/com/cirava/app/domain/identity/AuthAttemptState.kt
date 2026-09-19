package com.cirava.app.domain.identity

import java.time.Instant

/**
 * The state of an in-flight attempt to sign in. Transient by nature: it exists from
 * the moment the user starts an attempt until it succeeds (producing a new
 * [SessionState]) or fails.
 */
sealed interface AuthAttemptState {

    data object Idle : AuthAttemptState

    data class InProgress(val method: AuthenticationMethod) : AuthAttemptState

    /**
     * A code was sent to [email]; the person now types it. [expiresAt] is the server's
     * deadline for this code, shown so the wait is never a mystery.
     */
    data class AwaitingCode(val email: String, val expiresAt: Instant) : AuthAttemptState

    data class Failed(val reason: AuthFailure) : AuthAttemptState

    /**
     * Sign-in cannot be attempted at all right now. Distinct from [Failed]: nothing was
     * tried and nothing was wrong with what the user did. Until a backend exists this
     * is the only reachable non-idle state, and the UI must say so plainly rather than
     * presenting a form that cannot submit.
     */
    data class Unavailable(val reason: UnavailableReason) : AuthAttemptState
}

enum class AuthFailure {
    /** The address is not one a code can be sent to. */
    InvalidEmail,

    /** The code the user entered does not match. */
    InvalidCode,

    /** The code was valid but its window has closed, or it was used up. */
    ExpiredCode,

    /** Too many codes or attempts in a short time; the server said when to try again. */
    RateLimited,

    /** The passkey ceremony was cancelled or produced no credential. */
    PasskeyCancelled,

    /** This device cannot run a passkey ceremony (no credential provider, or the app's origin is not yet published). */
    PasskeyUnavailable,

    /** The passkey the device offered is not registered with Cirava. */
    PasskeyNotRegistered,

    /** The server has paused this account. */
    AccountLocked,

    /** The device has no route to the service. */
    NetworkUnavailable,

    /** The service answered, but not with anything the client can act on. */
    Unexpected
}

enum class UnavailableReason {
    /** There is no authentication service to talk to yet. */
    NoBackend,

    /** The service exists but is currently unreachable or degraded. */
    ServiceUnavailable
}
