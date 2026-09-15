package com.cirava.app.core.navigation

import com.cirava.app.domain.identity.SessionState

/**
 * Maps the app's standing to the graph a user should land in. Pure, so every
 * combination is a one-line unit test and the launch gate has no logic of its own.
 *
 * Precedence: a live session always wins — a signed-in user is never shown onboarding
 * again on this install. Every non-live state routes to the auth graph, which is
 * responsible for saying *why* (expired, revoked, locked) rather than this resolver
 * pretending those are all the same as "never signed in". Onboarding only applies
 * to a fresh install that has never had a session.
 */
object RouteResolver {

    fun startGraph(state: SessionState, onboardingCompleted: Boolean): String = when (state) {
        is SessionState.Authenticated -> CiravaDestinations.Main.GRAPH
        SessionState.Unauthenticated ->
            if (onboardingCompleted) CiravaDestinations.Auth.GRAPH
            else CiravaDestinations.Onboarding.GRAPH
        is SessionState.Expired,
        SessionState.Revoked,
        SessionState.RecoveryRequired,
        SessionState.Locked -> CiravaDestinations.Auth.GRAPH
    }
}
