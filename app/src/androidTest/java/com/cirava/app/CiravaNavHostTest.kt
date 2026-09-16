package com.cirava.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.testing.TestIdentity
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The navigation host renders the right graph for a given standing, and the graphs
 * wire their callbacks. No DI: the host takes state, lambdas and a real circle stack.
 */
class CiravaNavHostTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val now = Instant.parse("2026-09-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct_nav")

    private fun host(startGraph: String, sessionState: SessionState, attempt: AuthAttemptState = AuthAttemptState.Idle,
                     onOnboardingFinished: () -> Unit = {}, onSignIn: (AuthenticationMethod) -> Unit = {}, onSignOut: () -> Unit = {}) {
        val identity = TestIdentity(sessionState)
        val stack = TestCircles.stack(identity, clock)
        val circles = stack.viewModel
        val locationStack = TestLocation.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack.repository, stack.grants)
        val location = locationStack.viewModel
        val mapStack = TestMap.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, locationStack)
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = startGraph,
                    sessionState = sessionState,
                    attemptState = attempt,
                    circles = circles,
                    location = location,
                    map = mapStack.mapViewModel,
                    places = mapStack.placesViewModel,
                    onOnboardingFinished = onOnboardingFinished,
                    onSignIn = onSignIn,
                    onSignOut = onSignOut
                )
            }
        }
    }

    @Test
    fun freshInstall_rendersOnboardingStartDestination() {
        host(CiravaDestinations.Onboarding.GRAPH, SessionState.Unauthenticated)
        composeTestRule.onNodeWithText("Know the people you care about are okay").assertIsDisplayed()
    }

    @Test
    fun onboarding_getStarted_marksCompleteAndLandsOnAuth() {
        var completed = false
        host(CiravaDestinations.Onboarding.GRAPH, SessionState.Unauthenticated, onOnboardingFinished = { completed = true })
        repeat(3) { composeTestRule.onNodeWithText("Next").performClick() }
        composeTestRule.onNodeWithText("Get started").performClick()
        assertEquals(true, completed)
        composeTestRule.onNodeWithText("Sign in to Cirava").assertIsDisplayed()
    }

    @Test
    fun authGraph_unavailableAttempt_saysSoPlainly() {
        var requested: AuthenticationMethod? = null
        host(
            CiravaDestinations.Auth.GRAPH, SessionState.Unauthenticated,
            attempt = AuthAttemptState.Unavailable(UnavailableReason.NoBackend),
            onSignIn = { requested = it }
        )
        composeTestRule.onNodeWithText("Sign-in isn't available yet").assertIsDisplayed()
        composeTestRule.onNodeWithText("Continue").performClick()
        assertEquals(AuthenticationMethod.Passkey, requested)
    }

    @Test
    fun expiredSession_explainsWhy() {
        val expired = (TestIdentity.authenticated(me, now).sessionState.value as SessionState.Authenticated).session
        host(CiravaDestinations.Auth.GRAPH, SessionState.Expired(expired))
        composeTestRule.onNodeWithText("Your session ended").assertIsDisplayed()
    }

    @Test
    fun authenticated_startsOnCirclesAndReachesSessionScreen() {
        var signedOut = false
        val state = TestIdentity.authenticated(me, now).sessionState.value
        host(CiravaDestinations.Main.GRAPH, state, onSignOut = { signedOut = true })
        composeTestRule.onNodeWithText("No circles yet").assertIsDisplayed()
        composeTestRule.onNodeWithText("You").performClick()
        composeTestRule.onNodeWithText("You're signed in").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign out of this device").performClick()
        assertEquals(true, signedOut)
    }
}
