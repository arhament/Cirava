package com.cirava.app.domain.identity

import kotlinx.coroutines.flow.StateFlow

/**
 * The app's entire view of "who am I, and am I signed in". UI and use cases depend on
 * this and nothing below it.
 *
 * Implementation boundary: the local implementation owns the secure store and session
 * evaluation. Anything that needs a server is expressed here so the contract is fixed
 * now, and answers [AuthAttemptState.Unavailable] until a backend exists — it never
 * pretends. The server independently enforces authorization on every request
 * regardless of what this repository reports.
 */
interface IdentityRepository {

    /** Current standing. Evaluated from the secure store on first access. */
    val sessionState: StateFlow<SessionState>

    /**
     * Suspends until the persisted session has been evaluated, then returns the
     * standing. The launch gate uses this so it never renders a provisional answer
     * and then corrects itself — a welcome screen that flashes before the app is a
     * small thing that reads as "it wasn't sure who I was".
     */
    suspend fun awaitSessionState(): SessionState

    /**
     * Starts a sign-in with the given method. Until a backend exists this returns
     * [AuthAttemptState.Unavailable] with [UnavailableReason.NoBackend].
     */
    suspend fun beginSignIn(method: AuthenticationMethod): AuthAttemptState

    /**
     * Ends the local session: credential material is wiped and [sessionState] becomes
     * [SessionState.Unauthenticated]. Server-side revocation of the session is a
     * separate, backend-requiring step; local sign-out must succeed even offline.
     */
    suspend fun signOut()
}
