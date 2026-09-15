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
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * The navigation host renders the right graph for a given standing, and the graphs
 * wire their callbacks. No ViewModel, no DI: the host takes state and lambdas.
 */
class CiravaNavHostTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val session = Session(
        accountId = AccountId("acct_nav"),
        deviceId = DeviceId("dev_nav"),
        method = AuthenticationMethod.Passkey,
        issuedAt = Instant.parse("2026-09-15T10:00:00Z"),
        expiresAt = Instant.parse("2026-10-15T10:00:00Z")
    )

    @Test
    fun freshInstall_rendersOnboardingStartDestination() {
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Onboarding.GRAPH,
                    sessionState = SessionState.Unauthenticated,
                    attemptState = AuthAttemptState.Idle,
                    onOnboardingFinished = {},
                    onSignIn = {},
                    onSignOut = {}
                )
            }
        }
        composeTestRule.onNodeWithText("Know the people you care about are okay").assertIsDisplayed()
    }

    @Test
    fun onboarding_getStarted_marksCompleteAndLandsOnAuth() {
        var completed = false
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Onboarding.GRAPH,
                    sessionState = SessionState.Unauthenticated,
                    attemptState = AuthAttemptState.Idle,
                    onOnboardingFinished = { completed = true },
                    onSignIn = {},
                    onSignOut = {}
                )
            }
        }
        repeat(3) { composeTestRule.onNodeWithText("Next").performClick() }
        composeTestRule.onNodeWithText("Get started").performClick()

        assertEquals(true, completed)
        composeTestRule.onNodeWithText("Sign in to Cirava").assertIsDisplayed()
    }

    @Test
    fun authGraph_unavailableAttempt_saysSoPlainly() {
        var requested: AuthenticationMethod? = null
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Auth.GRAPH,
                    sessionState = SessionState.Unauthenticated,
                    attemptState = AuthAttemptState.Unavailable(UnavailableReason.NoBackend),
                    onOnboardingFinished = {},
                    onSignIn = { requested = it },
                    onSignOut = {}
                )
            }
        }
        composeTestRule.onNodeWithText("Sign-in isn't available yet").assertIsDisplayed()
        composeTestRule.onNodeWithText("Continue").performClick()
        assertEquals(AuthenticationMethod.Passkey, requested)
    }

    @Test
    fun expiredSession_explainsWhy() {
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Auth.GRAPH,
                    sessionState = SessionState.Expired(session),
                    attemptState = AuthAttemptState.Idle,
                    onOnboardingFinished = {},
                    onSignIn = {},
                    onSignOut = {}
                )
            }
        }
        composeTestRule.onNodeWithText("Your session ended").assertIsDisplayed()
    }

    @Test
    fun authenticated_rendersSessionScreenAndSignOutIsVisible() {
        var signedOut = false
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Main.GRAPH,
                    sessionState = SessionState.Authenticated(session),
                    attemptState = AuthAttemptState.Idle,
                    onOnboardingFinished = {},
                    onSignIn = {},
                    onSignOut = { signedOut = true }
                )
            }
        }
        composeTestRule.onNodeWithText("You're signed in").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign out of this device").performClick()
        assertEquals(true, signedOut)
    }
}
