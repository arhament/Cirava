package com.cirava.app.features.circles

import com.cirava.app.testing.openTab
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The real circle flows on hardware: the actual ViewModel, services, evaluator and
 * in-memory repository, driven through the real screens. Only identity is a test
 * double, because sign-in requires a backend.
 */
class CircleFlowTest {

    @get:Rule
    // An explicit ActivityScenario: the rule waits for RESUMED before the test body runs,
    // which createComposeRule() did not guarantee on MIUI (TESTING.md, "No compose hierarchies").
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-09-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct_me")

    @Before
    fun launchSignedIn() {
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val identity = TestIdentity.authenticated(me, now)
        val stack = TestCircles.stack(identity, clock)
        val circles = stack.viewModel
        val locationStack = TestLocation.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack.repository, stack.grants)
        val location = locationStack.viewModel
        val mapStack = TestMap.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, locationStack, stack.repository)
        val sessionState = identity.sessionState.value
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Main.GRAPH,
                    sessionState = sessionState,
                    attemptState = AuthAttemptState.Idle,
                    circles = circles,
                    location = location,
                    map = mapStack.mapViewModel,
                    places = mapStack.placesViewModel,
                    notifications = TestNotifications.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack).viewModel,
                    safety = TestSafety.stack(identity, clock, stack, AppForegroundState()).viewModel,
                    driving = TestDriving.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, stack, TestDriving.FakeLocation(), TestSafety.stack(identity, clock, stack, AppForegroundState()).service, AppForegroundState()).viewModel,
                    messaging = TestMessaging.stack(identity, clock, stack).viewModel,
                    account = TestAccount.host(),
                    onOnboardingFinished = {},
                    onSignOut = {}
                )
            }
        }
        // The app opens on the map; these flows begin from the circles list, as a person would.
        composeTestRule.openTab("circles")
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText("No circles yet")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun createCircle(name: String, temporary: Boolean = false) {
        composeTestRule.onNodeWithText("Create a circle").performClick()
        composeTestRule.onNodeWithText("Name").performTextInput(name)
        if (temporary) composeTestRule.onNodeWithText("For an occasion").performClick()
        composeTestRule.onNodeWithText("Create").performClick()
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun emptyOverview_createPermanentCircle_landsOnDetailAsOwner() {
        composeTestRule.onNodeWithText("No circles yet").assertIsDisplayed()
        createCircle("Family")

        composeTestRule.onNodeWithText("Family").assertIsDisplayed()
        composeTestRule.onNodeWithText("Ongoing · Active").assertIsDisplayed()
        composeTestRule.onNodeWithText("You · Owner · Active").assertIsDisplayed()
        // The evaluator's own decisions, rendered with their reasons.
        composeTestRule.onNodeWithText("Dissolve the circle").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Yes — you're the owner").onFirst().assertIsDisplayed()
        // Shown twice on purpose: on the permission row and under the disabled Leave button.
        composeTestRule.onAllNodesWithText("No — hand ownership to someone else first").onFirst().assertIsDisplayed()
        composeTestRule.onNodeWithText("Leave").assertIsNotEnabled()
        composeTestRule.onNodeWithText("Dissolve circle").assertIsEnabled()
    }

    @Test
    fun createTemporaryCircle_showsItsEnding() {
        createCircle("Hunza trip", temporary = true)
        composeTestRule.onNodeWithText("This circle ends on its own").assertIsDisplayed()
        composeTestRule.onNodeWithText("Ends in 1d 0h · Active").assertIsDisplayed()
    }

    @Test
    fun invite_isHonestAboutDelivery_andInvitationsCanBeCreatedAndCancelled() {
        createCircle("Family")
        composeTestRule.onNodeWithText("Invite people").performClick()

        composeTestRule.onNodeWithText("Invitations can't be sent from this build").assertIsDisplayed()
        composeTestRule.onNodeWithText("No pending invitations").assertIsDisplayed()

        composeTestRule.onNodeWithText("Create invitation link").performClick()
        composeTestRule.onNodeWithText("Link invitation").assertIsDisplayed()
        composeTestRule.onNodeWithText("Expires in 7d 0h").assertIsDisplayed()

        composeTestRule.onNodeWithText("Cancel").performClick()
        composeTestRule.onNodeWithText("No pending invitations").assertIsDisplayed()
    }

    @Test
    fun createButtonIsDisabledUntilNameIsValid() {
        composeTestRule.onNodeWithText("Create a circle").performClick()
        composeTestRule.onNodeWithText("Create").assertIsNotEnabled()
        composeTestRule.onNodeWithText("Name").performTextInput("   ")
        composeTestRule.onNodeWithText("Create").assertIsNotEnabled()
    }

    @Test
    fun dissolve_asksFirst_andCancelKeepsTheCircle() {
        createCircle("Temp")
        composeTestRule.onNodeWithText("Dissolve circle").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Dissolve this circle?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Cancel").performClick()
        // Still here: one tap never ends a circle.
        composeTestRule.onNodeWithText("Dissolve circle").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun dissolve_returnsToEmptyOverview() {
        createCircle("Temp")
        // The Actions section is below the fold on a scrolling screen.
        composeTestRule.onNodeWithText("Dissolve circle").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("circle.confirm").performClick()
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodes(hasText("No circles yet")).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("No circles yet").assertIsDisplayed()
    }

    @Test
    fun whatIsShared_isHonestlyEmpty_noFakeMap() {
        createCircle("Family")
        composeTestRule.onNodeWithText("What is shared").assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "No location is being shared. You're the only person here — and being in a circle never shares anything by itself."
        ).assertIsDisplayed()
    }
}
