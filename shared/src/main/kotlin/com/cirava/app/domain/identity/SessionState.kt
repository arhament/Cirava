package com.cirava.app.domain.identity

/**
 * The client's current standing with respect to a session. This is a *lifecycle* model:
 * it answers "is this app signed in, and if not, why not".
 *
 * It is separate from [AuthAttemptState], which describes an in-flight attempt to
 * change this standing. Folding the two together produces states like "authenticated
 * but also authenticating", which the UI then has to guess its way through.
 *
 * Only [Unauthenticated], [Authenticated] and [Expired] can be reached without a
 * backend; the rest are surfaced by the server and are modelled now so the routing and
 * UI contract for them is fixed before any backend exists (see SECURITY.md).
 */
sealed interface SessionState {

    /** No session. The normal state before sign-in and after sign-out. */
    data object Unauthenticated : SessionState

    /** A session whose expiry is in the future, as far as this device can tell. */
    data class Authenticated(val session: Session) : SessionState

    /**
     * A session whose expiry has passed. The user is not signed in, but the app can
     * say *why* — which is the difference between "sign in again" and a confusing
     * bounce to a welcome screen.
     */
    data class Expired(val session: Session) : SessionState

    /** The server invalidated this session — sign-out-all, or an admin action. */
    data object Revoked : SessionState

    /** The account exists but cannot be used until recovery completes. */
    data object RecoveryRequired : SessionState

    /** The server has locked the account (abuse controls). Not resolvable client-side. */
    data object Locked : SessionState
}
