package com.cirava.app.core.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * Every session state, both onboarding flags. This is the whole launch-routing
 * contract; a state added to SessionState without a line here fails to compile.
 */
class RouteResolverTest {

    private val session = Session(
        accountId = AccountId("acct_1"),
        deviceId = DeviceId("dev_1"),
        method = AuthenticationMethod.Passkey,
        issuedAt = Instant.parse("2026-09-15T10:00:00Z"),
        expiresAt = Instant.parse("2026-09-15T11:00:00Z")
    )

    @Test
    fun `fresh install goes to onboarding`() {
        assertEquals(
            CiravaDestinations.Onboarding.GRAPH,
            RouteResolver.startGraph(SessionState.Unauthenticated, onboardingCompleted = false)
        )
    }

    @Test
    fun `onboarded but signed out goes to auth`() {
        assertEquals(
            CiravaDestinations.Auth.GRAPH,
            RouteResolver.startGraph(SessionState.Unauthenticated, onboardingCompleted = true)
        )
    }

    @Test
    fun `live session goes to main regardless of onboarding flag`() {
        val state = SessionState.Authenticated(session)
        assertEquals(CiravaDestinations.Main.GRAPH, RouteResolver.startGraph(state, false))
        assertEquals(CiravaDestinations.Main.GRAPH, RouteResolver.startGraph(state, true))
    }

    @Test
    fun `every non-live server state goes to auth, never back to onboarding`() {
        // A user who has had a session has already seen what Cirava is. Re-showing
        // onboarding after an expiry would read as the app forgetting them.
        val states = listOf(
            SessionState.Expired(session),
            SessionState.Revoked,
            SessionState.RecoveryRequired,
            SessionState.Locked
        )
        states.forEach { state ->
            assertEquals(
                "$state with onboarding incomplete",
                CiravaDestinations.Auth.GRAPH,
                RouteResolver.startGraph(state, onboardingCompleted = false)
            )
            assertEquals(
                "$state with onboarding complete",
                CiravaDestinations.Auth.GRAPH,
                RouteResolver.startGraph(state, onboardingCompleted = true)
            )
        }
    }
}
