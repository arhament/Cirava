package com.cirava.app.features.safety

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The two safety surfaces whose state can change underneath the person, driven by
 * state alone: the help dialog while its audience disappears, and the start form while
 * its audience list re-emits. No services, no clock — just the composables and the
 * exact states the review found (Phase 8 hardening).
 */
class SafetyScreenStateTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val me = AccountId("acct_me")
    private val family = Circle(CircleId("c-family"), "Family", CircleKind.Permanent, me, now)
    private val work = Circle(CircleId("c-work"), "Work", CircleKind.Permanent, me, now)

    private fun content(audiences: List<AudienceOption>) = SafetyOverviewState.Content(
        activeSession = null, activeCircleName = null, myOpenAlerts = emptyList(), audienceOpenAlerts = emptyList(),
        recentSessions = emptyList(), recentAlerts = emptyList(), audiences = audiences, now = now
    )

    private fun waitForText(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitForDescription(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitForNoText(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun helpDialog_whoseAudienceDisappears_becomesAnUnavailableState_withoutCrashing() {
        val state = mutableStateOf<SafetyOverviewState>(content(listOf(AudienceOption(family, 2))))
        var requested: CircleId? = null
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val s by state
            CiravaTheme {
                SafetyHomeContent(
                    remoteDeliveryAvailable = false,
                    state = s, onBack = {}, onStartCheckIn = {}, onCompleteSession = {}, onCancelSession = {}, onResolveAlert = {},
                    onRequestHelp = { requested = it }, onOpenAlert = {}, onOpenSettings = {}, onReset = {}
                )
            }
        }
        waitForText("Ask for help")
        composeTestRule.onNodeWithText("Ask for help").performClick()
        waitForText("Ask for help?")
        composeTestRule.onNodeWithText("Circle: Family").assertIsDisplayed()

        // The only circle ends while the dialog is open.
        state.value = content(emptyList())
        waitForText("You're no longer in a circle that could be asked")
        assertTrue(composeTestRule.onAllNodes(hasText("Yes, ask for help")).fetchSemanticsNodes().isEmpty())
        composeTestRule.onNodeWithText("Close").performClick()
        waitForNoText("Ask for help?")
        assertNull(requested)
        // And the home screen itself is in its honest empty state, still without a crash.
        composeTestRule.onNodeWithText("A check-in needs someone to check on you").assertIsDisplayed()
    }

    @Test
    fun helpDialog_withSeveralCircles_keepsTheChosenOne_whenAnotherDisappears() {
        val state = mutableStateOf<SafetyOverviewState>(content(listOf(AudienceOption(family, 2), AudienceOption(work, 1))))
        var requested: CircleId? = null
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val s by state
            CiravaTheme {
                SafetyHomeContent(
                    remoteDeliveryAvailable = false,
                    state = s, onBack = {}, onStartCheckIn = {}, onCompleteSession = {}, onCancelSession = {}, onResolveAlert = {},
                    onRequestHelp = { requested = it }, onOpenAlert = {}, onOpenSettings = {}, onReset = {}
                )
            }
        }
        waitForText("Ask for help")
        composeTestRule.onNodeWithText("Ask for help").performClick()
        waitForText("Ask for help?")
        composeTestRule.onNodeWithText("Work").performClick()
        state.value = content(listOf(AudienceOption(work, 1)))
        waitForText("Circle: Work")
        composeTestRule.onNodeWithText("Yes, ask for help").performClick()
        assertEquals(work.id, requested)
    }

    @Test
    fun helpDialog_whoseChosenCircleDisappears_clearsTheChoice_andNeverSwapsToAnother() {
        val state = mutableStateOf<SafetyOverviewState>(content(listOf(AudienceOption(family, 2), AudienceOption(work, 1))))
        var requested: CircleId? = null
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val s by state
            CiravaTheme {
                SafetyHomeContent(
                    remoteDeliveryAvailable = false,
                    state = s, onBack = {}, onStartCheckIn = {}, onCompleteSession = {}, onCancelSession = {}, onResolveAlert = {},
                    onRequestHelp = { requested = it }, onOpenAlert = {}, onOpenSettings = {}, onReset = {}
                )
            }
        }
        waitForText("Ask for help")
        composeTestRule.onNodeWithText("Ask for help").performClick()
        waitForText("Ask for help?")
        composeTestRule.onNodeWithText("Work").performClick()
        // Work ends while the dialog is open: the choice is cleared and said; Family is not chosen for them.
        state.value = content(listOf(AudienceOption(family, 2)))
        waitForText("The circle you chose is no longer available")
        assertTrue(composeTestRule.onAllNodes(hasText("Yes, ask for help")).fetchSemanticsNodes().isEmpty())
        assertNull(requested)
        // Choosing again, explicitly, works.
        composeTestRule.onNodeWithText("Family").performClick()
        waitForText("Circle: Family")
        composeTestRule.onNodeWithText("Yes, ask for help").performClick()
        assertEquals(family.id, requested)
    }

    @Test
    fun startForm_keepsTheChosenCircle_whenTheListReEmits_andClearsItWhenItDisappears() {
        val audiences = mutableStateOf(listOf(AudienceOption(family, 1), AudienceOption(work, 1)))
        var started: Pair<CircleId, SafetySessionKind>? = null
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val a by audiences
            CiravaTheme {
                StartCheckInContent(
                    audiences = a,
                    remoteDeliveryAvailable = false,
                    preferences = SafetyPreferences(defaultAudience = family.id, defaultDuration = Duration.ofHours(1)),
                    onStart = { id, kind, _, _, _ -> started = id to kind },
                    onCancel = {}
                )
            }
        }
        waitForText("Who should be waiting")
        composeTestRule.onNode(hasContentDescription("Family, 1 other member")).assertIsDisplayed()
        composeTestRule.onNode(hasContentDescription("Work, 1 other member")).performClick()
        composeTestRule.onNode(hasContentDescription("Work, 1 other member") and isSelected()).assertIsDisplayed()

        // Someone joins Family: the list re-emits with a new count. The choice must not move.
        audiences.value = listOf(AudienceOption(family, 2), AudienceOption(work, 1))
        waitForDescription("Family, 2 other members")
        composeTestRule.onNode(hasContentDescription("Work, 1 other member") and isSelected()).assertIsDisplayed()
        composeTestRule.onNodeWithText("Start check-in").assertIsEnabled()

        // Work disappears: the choice is cleared and said, never swapped for Family.
        audiences.value = listOf(AudienceOption(family, 2))
        waitForText("The circle you chose is no longer available")
        composeTestRule.onNodeWithText("Start check-in").assertIsNotEnabled()
        assertTrue(composeTestRule.onAllNodes(hasContentDescription("Family, 2 other members") and isSelected()).fetchSemanticsNodes().isEmpty())
        assertNull(started)

        // Choosing again works, and starts against exactly that circle.
        composeTestRule.onNode(hasContentDescription("Family, 2 other members")).performClick()
        composeTestRule.onNodeWithText("Start check-in").performClick()
        assertEquals(family.id to SafetySessionKind.CheckIn, started)
    }

    @Test
    fun startForm_followsTheDefault_untilThePersonChooses() {
        val audiences = mutableStateOf(emptyList<AudienceOption>())
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val a by audiences
            CiravaTheme {
                StartCheckInContent(
                    audiences = a,
                    remoteDeliveryAvailable = false,
                    preferences = SafetyPreferences(defaultAudience = work.id, defaultDuration = Duration.ofHours(1)),
                    onStart = { _, _, _, _, _ -> },
                    onCancel = {}
                )
            }
        }
        waitForText("Who should be waiting")
        composeTestRule.onNodeWithText("Start check-in").assertIsNotEnabled()
        // The list arrives late (it is derived asynchronously): the default is applied then, not lost.
        audiences.value = listOf(AudienceOption(family, 1), AudienceOption(work, 3))
        waitForDescription("Work, 3 other members")
        composeTestRule.onNode(hasContentDescription("Work, 3 other members") and isSelected()).assertIsDisplayed()
        composeTestRule.onNodeWithText("Start check-in").assertIsEnabled()
    }

    /**
     * The caveat about reaching other people is a claim about the build, so it has to follow the
     * build rather than be compiled in. It said "Cirava can't yet deliver them to anyone else's
     * phone" as a constant, which was exactly true until Phase 16 bound a gateway and a lie
     * afterwards (docs/adr/0045). Both directions are pinned, because understating what happened is
     * as dishonest as overstating it: somebody told nobody had been reached might not call the
     * person they should have.
     */
    @Test
    fun home_saysCiravaCannotReachAnyone_onlyWhileThatIsTrue() {
        val available = mutableStateOf(false)
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            val remote by available
            CiravaTheme {
                SafetyHomeContent(
                    remoteDeliveryAvailable = remote,
                    state = content(listOf(AudienceOption(family, 2))), onBack = {}, onStartCheckIn = {},
                    onCompleteSession = {}, onCancelSession = {}, onResolveAlert = {},
                    onRequestHelp = {}, onOpenAlert = {}, onOpenSettings = {}, onReset = {}
                )
            }
        }
        waitForText(CANNOT_REACH)

        // A gateway exists: the caveat goes away rather than being replaced by a different one,
        // because the screen already shows what actually happened, per person.
        available.value = true
        waitForNoText(CANNOT_REACH)

        // The one thing that is true either way is still said.
        composeTestRule.onNodeWithText("call your local emergency number", substring = true).assertIsDisplayed()
    }

    private companion object {
        /** A fragment of the unavailable sentence in `SafetyCopy.remoteLimitation`, long enough to be it. */
        const val CANNOT_REACH = "can't deliver them to anyone else's phone"
    }
}
