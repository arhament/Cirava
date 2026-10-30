package com.cirava.app.features.you

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cirava.app.data.billing.PlanOffer
import com.cirava.app.features.circles.CirclesOverviewScreen
import com.cirava.app.features.circles.CirclesOverviewState
import com.cirava.app.features.circles.PlanShortcuts
import com.cirava.app.features.membership.MembershipScreen
import com.cirava.app.features.membership.MembershipState
import com.cirava.app.features.membership.OwnedCircle
import com.cirava.app.features.membership.StoreState
import com.cirava.app.ui.theme.CiravaTheme
import com.cirava.contract.v1.BillingPlans
import com.cirava.contract.v1.BillingProducts
import com.cirava.contract.v1.EntitlementsResponse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

/**
 * The redesigned screens at the largest system font scale (200 %). Set inside the test, so the
 * phone's own settings are never changed. Every row must still be reachable and readable: nothing
 * clipped away, nothing pushed off a screen that cannot scroll.
 */
@RunWith(AndroidJUnit4::class)
class LargeTextTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun large(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale = 2f)) { CiravaTheme { content() } }
        }
    }

    @Test
    fun theYouHub_atDoubleText_reachesEveryRow() {
        large {
            YouScreen(
                accountLine = "someone.with.a.long.address@example.com", accountKey = "acct", versionName = "1.0",
                go = YouDestinations({}, {}, {}, {}, {}, {}, {}, {}, {}), onSignOut = {}, displayName = "Ammi Jaan", onSaveName = {}
            )
        }
        rule.onNodeWithTag("you.name").assertIsDisplayed()
        for (row in listOf("Emergency contacts", "Automations", "Privacy & data", "About Cirava", "Sign out")) {
            rule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText(row))
            rule.onNodeWithText(row).assertIsDisplayed()
        }
    }

    @Test
    fun circles_atDoubleText_reachesThePlanner() {
        large {
            CirclesOverviewScreen(
                state = CirclesOverviewState.Content(emptyList()), now = Instant.EPOCH, onCreate = {}, onOpen = {},
                plan = PlanShortcuts({}, {}, {}, {}, {}, {})
            )
        }
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("Announcements"))
        rule.onNodeWithText("Announcements").assertIsDisplayed()
    }

    @Test
    fun membership_atDoubleText_keepsSafetyFirst_andTheBuyButtonsReachable() {
        large {
            MembershipScreen(
                state = MembershipState.Content(
                    EntitlementsResponse(plan = BillingPlans.FREE, features = emptyList(), enforced = true, purchasable = true, serverTime = Instant.EPOCH),
                    StoreState.Ready(listOf(PlanOffer(BillingProducts.PLUS, "Cirava Plus", "Rs 900.00", "P1M", Unit)))
                ),
                message = null, ownedCircles = listOf(OwnedCircle("c1", "Family")),
                onBack = {}, onRetry = {}, onBuy = { _, _ -> }, onSetFamilyCircle = {}, onConsumeMessage = {}
            )
        }
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("Check-ins and asking for help"))
        rule.onNodeWithText("Check-ins and asking for help").assertIsDisplayed()
        // A lazy list composes rows as they come into view: scroll the list itself to the row.
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasTestTag("membership.buy.${BillingProducts.PLUS}"))
        rule.onNodeWithTag("membership.buy.${BillingProducts.PLUS}").assertIsDisplayed()
    }
}
