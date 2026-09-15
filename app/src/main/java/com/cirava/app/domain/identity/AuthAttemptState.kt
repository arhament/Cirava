package com.cirava.app.domain.identity

/**
 * The state of an in-flight attempt to sign in. Transient by nature: it exists from
 * the moment the user starts an attempt until it succeeds (producing a new
 * [SessionState]) or fails.
 */
sealed interface AuthAttemptState {

    data object Idle : AuthAttemptState

    data class InProgress(val method: AuthenticationMethod) : AuthAttemptState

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
    /** The code the user entered does not match. */
    InvalidCode,

    /** The code was valid but its window has closed. */
    ExpiredCode,

    /** The passkey ceremony was cancelled or produced no credential. */
    PasskeyCancelled,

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
