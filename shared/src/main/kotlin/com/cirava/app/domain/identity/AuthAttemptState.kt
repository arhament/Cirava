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

    // ---- passkeys (docs/adr/0046) ---------------------------------------------------------------
    // One value per thing the person can do about it. These were three, and "PasskeyUnavailable"
    // absorbed everything: no credential provider, an app that is not associated with the relying
    // party, a failed screen-lock check and a server refusal all read "Passkeys aren't available on
    // this device yet". That is not only unhelpful copy — it is why a misconfigured relying party
    // took a repository audit to find instead of being legible from the screen.

    /** The person dismissed the system sheet, or it timed out. Nothing was created and nothing is wrong. */
    PasskeyCancelled,

    /** This device has no credential provider that can hold a passkey. */
    PasskeyNoProvider,

    /**
     * The credential provider refused because **this build is not associated with the relying party**
     * — `assetlinks.json` missing, unreachable, or without this package and signing certificate.
     * A configuration fault on Cirava's side, not the person's, and the one failure whose message
     * has to say so plainly.
     */
    PasskeyAppNotAssociated,

    /** The device cannot verify the person (no screen lock, or biometric/PIN verification failed). */
    PasskeyScreenLockNeeded,

    /** This device already holds a Cirava passkey for this account; there is nothing to add. */
    PasskeyAlreadyOnThisDevice,

    /** Passkeys cannot run here at all: too old an Android, or an unsupported provider. */
    PasskeyUnavailable,

    /** The device had no Cirava passkey to offer. */
    PasskeyNotRegistered,

    /** The device offered a passkey Cirava no longer knows — removed from the account, or the account deleted. */
    PasskeyRevoked,

    /** The server's challenge was already used or has timed out. Starting again is the whole fix. */
    PasskeyChallengeExpired,

    /** The server verified the credential and refused it. Deliberately says no more than that. */
    PasskeyRejected,

    /** Something interrupted the ceremony; retrying is reasonable. */
    PasskeyInterrupted,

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
