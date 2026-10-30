package com.cirava.app

import com.cirava.app.testing.openTab
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.cirava.app.domain.identity.AccountSummary
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.DeviceSession
import com.cirava.app.domain.identity.RegisteredPasskey
import com.cirava.app.domain.identity.SecurityEvent
import com.cirava.app.features.auth.AccountHost
import com.cirava.app.features.auth.AccountUiState
import com.cirava.app.features.auth.AuthActions
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.testing.TestDriving
import com.cirava.app.testing.TestAccount
import com.cirava.app.testing.TestMessaging
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.testing.TestNotifications
import com.cirava.app.testing.TestSafety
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
    // An explicit ActivityScenario: the rule waits for RESUMED before the test body runs,
    // which createComposeRule() did not guarantee on MIUI (TESTING.md, "No compose hierarchies").
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-09-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct_nav")

    private fun host(startGraph: String, sessionState: SessionState, attempt: AuthAttemptState = AuthAttemptState.Idle, account: AccountHost = TestAccount.host(),
                     onOnboardingFinished: () -> Unit = {}, auth: AuthActions = AuthActions(), onSignOut: () -> Unit = {}) {
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val identity = TestIdentity(sessionState)
        val stack = TestCircles.stack(identity, clock)
        val circles = stack.viewModel
        val locationStack = TestLocation.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack.repository, stack.grants)
        val location = locationStack.viewModel
        val mapStack = TestMap.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, locationStack, stack.repository)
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
                    notifications = TestNotifications.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack).viewModel,
                    safety = TestSafety.stack(identity, clock, stack, AppForegroundState()).viewModel,
                    driving = TestDriving.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack, TestDriving.FakeLocation(), TestSafety.stack(identity, clock, stack, AppForegroundState()).service, AppForegroundState()).viewModel,
                    messaging = TestMessaging.stack(identity, clock, stack).viewModel,
                    account = account,
                    onOnboardingFinished = onOnboardingFinished,
                    auth = auth,
                    onSignOut = onSignOut
                )
            }
        }
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(isRoot()).fetchSemanticsNodes().isNotEmpty() }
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
        var requested: String? = null
        host(
            CiravaDestinations.Auth.GRAPH, SessionState.Unauthenticated,
            attempt = AuthAttemptState.Unavailable(UnavailableReason.NoBackend),
            auth = AuthActions(onRequestCode = { requested = it })
        )
        composeTestRule.onNodeWithText("Sign-in isn't available on this build").assertIsDisplayed()
        // With no backend the form cannot submit: the button stays disabled and nothing is requested.
        composeTestRule.onNodeWithTag("auth.sendCode").assertIsNotEnabled()
        assertEquals(null, requested)
    }

    @Test
    fun authGraph_emailStep_asksForACode_thenShowsTheCodeStep() {
        var requested: String? = null
        var verified: String? = null
        host(CiravaDestinations.Auth.GRAPH, SessionState.Unauthenticated, auth = AuthActions(onRequestCode = { requested = it }, onVerifyCode = { verified = it }))
        composeTestRule.onNodeWithTag("auth.sendCode").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("auth.email").performTextInput("ana@example.com")
        composeTestRule.onNodeWithTag("auth.sendCode").performClick()
        assertEquals("ana@example.com", requested)
        assertEquals(null, verified)
    }

    @Test
    fun authGraph_codeStep_acceptsSixDigitsOnly() {
        var verified: String? = null
        var cancelled = false
        host(
            CiravaDestinations.Auth.GRAPH, SessionState.Unauthenticated,
            attempt = AuthAttemptState.AwaitingCode("ana@example.com", now.plusSeconds(600)),
            auth = AuthActions(onVerifyCode = { verified = it }, onCancel = { cancelled = true })
        )
        composeTestRule.onNodeWithText("We sent a 6-digit code to ana@example.com", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("auth.verify").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("auth.code").performTextInput("12ab34cd56")
        composeTestRule.onNodeWithTag("auth.verify").performClick()
        assertEquals("123456", verified)
        composeTestRule.onNodeWithTag("auth.cancel").performClick()
        assertEquals(true, cancelled)
    }

    @Test
    fun authGraph_lockedAccount_offersNoForm() {
        host(CiravaDestinations.Auth.GRAPH, SessionState.Locked)
        composeTestRule.onNodeWithText("This account is paused").assertIsDisplayed()
        composeTestRule.onAllNodesWithTag("auth.sendCode").assertCountEquals(0)
    }

    @Test
    fun expiredSession_explainsWhy() {
        val expired = (TestIdentity.authenticated(me, now).sessionState.value as SessionState.Authenticated).session
        host(CiravaDestinations.Auth.GRAPH, SessionState.Expired(expired))
        composeTestRule.onNodeWithText("Your session ended").assertIsDisplayed()
    }

    @Test
    fun authenticated_startsOnTheMap_withTabsToCirclesAndTheSessionScreen() {
        var signedOut = false
        val state = TestIdentity.authenticated(me, now).sessionState.value
        host(CiravaDestinations.Main.GRAPH, state, onSignOut = { signedOut = true })
        composeTestRule.onNodeWithText("On this map").assertIsDisplayed()
        composeTestRule.openTab("circles")
        composeTestRule.onNodeWithText("No circles yet").assertIsDisplayed()
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithTag("you.account").performClick()
        composeTestRule.onNodeWithText("You're signed in").assertIsDisplayed()
        // Offline account area: nothing is presented as known, sign-out still works.
        composeTestRule.onNodeWithText("Couldn't reach Cirava").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign out of this device").performClick()
        assertEquals(true, signedOut)
    }

    @Test
    fun sessionScreen_showsDevicesAndPasskeys_andRoutesActions() {
        val state = TestIdentity.authenticated(me, now).sessionState.value
        val account = TestAccount.host(
            AccountUiState.Content(
                AccountSummary(me, "ana@example.com", "Active", now, null, listOf(RegisteredPasskey("cred-1", "Xiaomi 14", now, null, true))),
                listOf(
                    DeviceSession("s-here", DeviceId("dev_test"), "Xiaomi 14", "android", AuthenticationMethod.Passkey, now, now, true),
                    DeviceSession("s-tablet", DeviceId("dev_tab"), "Tablet", "android", AuthenticationMethod.EmailCode, now, now, false)
                ),
                listOf(SecurityEvent("SignedIn", now, "Xiaomi 14", AuthenticationMethod.Passkey))
            )
        )
        host(CiravaDestinations.Main.GRAPH, state, account = account)
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithTag("you.account").performClick()
        composeTestRule.onNodeWithTag("account.email").assertTextEquals("ana@example.com")
        composeTestRule.onNodeWithContentDescription("Passkey Xiaomi 14").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Device Tablet").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Device Xiaomi 14, this device").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Sign out").onFirst().performClick()
        composeTestRule.onNodeWithTag("account.signOutOthers").performClick()
        composeTestRule.onNodeWithTag("account.delete").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Delete your account?").assertIsDisplayed()
        composeTestRule.onNodeWithTag("account.delete.confirm").performClick()
        assertEquals(listOf("load", "load", "revoke:s-tablet", "revokeOthers", "delete"), account.actions)
    }
}
