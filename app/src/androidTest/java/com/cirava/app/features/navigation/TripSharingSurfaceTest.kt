package com.cirava.app.features.navigation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.Eta
import com.cirava.app.domain.navigation.GuidanceAvailability
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.Polyline
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.RoutePlan
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.Trip
import com.cirava.app.domain.navigation.TripSnapshot
import com.cirava.app.domain.navigation.TripState
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The trip surface's sharing controls on a real device (docs/adr/0043).
 *
 * What is worth checking on a screen rather than in a unit test is what the person is
 * *told*: that a trip nobody was chosen for says so plainly, that the choice is one tap
 * in the same place as the withdrawal, and that the copy never promises more than Cirava
 * shares — a viewer sees a destination and an ETA, never a route.
 */
class TripSharingSurfaceTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = Instant.parse("2026-09-25T09:00:00Z")
    private val family = CircleId("circle_family")
    private val work = CircleId("circle_work")
    private val destination = NavigationDestination.atPoint(Coordinate(31.5500, 74.3500), "The clinic")

    private val route = RoutePlan(
        id = RouteId("r1"), origin = Coordinate(31.5200, 74.3500), destination = destination,
        mode = TravelMode.Drive, distanceMeters = 3300, duration = Duration.ofMinutes(20),
        polyline = Polyline.encode(listOf(Coordinate(31.5200, 74.3500), Coordinate(31.5500, 74.3500))),
        computedAt = now
    )

    private fun trip(state: TripState = TripState.Active) = Trip(
        id = com.cirava.app.domain.navigation.TripId("trip_1"), subject = AccountId("acct_me"),
        destination = destination, route = route, state = state, plannedAt = now,
        startedAt = if (state == TripState.Planned) null else now,
        endedAt = if (state.isTerminal) now.plusSeconds(600) else null
    )

    private fun ui(
        state: TripState = TripState.Active,
        audience: List<TripAudienceOption> = emptyList(),
        sharing: Boolean = false
    ) = TripUi(
        snapshot = TripSnapshot(trip = trip(state), eta = Eta.fromPlan(route, now)),
        guidance = GuidanceStatus(GuidanceAvailability.NotConfigured),
        routingAvailable = true,
        audience = audience,
        sharing = sharing
    )

    private fun show(ui: TripUi, onToggle: (CircleId) -> Unit = {}) {
        composeTestRule.setContent {
            CiravaTheme {
                TripSection(
                    ui = ui,
                    onChoose = {}, onStart = {}, onStartGuidance = {}, onStopGuidance = {},
                    onCancel = {}, onClear = {}, onOverview = {},
                    onToggleAudience = onToggle,
                    now = now
                )
            }
        }
    }

    @Test
    fun aTripWithCirclesToChooseFromSaysNobodyCanSeeItUntilOneIsChosen() {
        show(ui(audience = listOf(TripAudienceOption(family, "Family", selected = false))))

        composeTestRule.onNodeWithTag("trip.share.title").assertIsDisplayed()
        composeTestRule.onNodeWithTag("trip.share.${family.value}").assertIsDisplayed()
        composeTestRule.onNodeWithText("Nobody can see this trip.").assertIsDisplayed()
    }

    @Test
    fun aSharedTripPromisesADestinationAndAnEtaAndNotARoute() {
        show(ui(audience = listOf(TripAudienceOption(family, "Family", selected = true)), sharing = true))

        composeTestRule.onNodeWithTag("trip.share.state").assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "They can see where you're heading and when you'll arrive — not your route."
        ).assertIsDisplayed()
    }

    @Test
    fun tappingACircleAsksToShareWithExactlyThatCircle() {
        val tapped = mutableListOf<CircleId>()
        show(
            ui(audience = listOf(
                TripAudienceOption(family, "Family", selected = false),
                TripAudienceOption(work, "Work", selected = false)
            )),
            onToggle = { tapped += it }
        )

        composeTestRule.onNodeWithTag("trip.share.${work.value}").performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf(work), tapped)
    }

    @Test
    fun theSameControlWithdrawsACircleThatIsAlreadyFollowing() {
        val tapped = mutableListOf<CircleId>()
        show(
            ui(audience = listOf(TripAudienceOption(family, "Family", selected = true)), sharing = true),
            onToggle = { tapped += it }
        )

        // Sharing and stopping are one decision in one place, not a setting elsewhere.
        composeTestRule.onNodeWithTag("trip.share.${family.value}").performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf(family), tapped)
    }

    @Test
    fun aFinishedTripOffersNoSharingControlsAtAll() {
        show(ui(state = TripState.Completed, audience = listOf(TripAudienceOption(family, "Family", selected = false))))

        composeTestRule.onNodeWithTag("trip.share.title").assertDoesNotExist()
        composeTestRule.onNodeWithTag("trip.share.${family.value}").assertDoesNotExist()
    }

    @Test
    fun aBuildWithNoBackendShowsNoSharingControlsRatherThanDeadOnes() {
        // The view model hands an empty audience when sharing is unavailable; the surface
        // must then offer nothing rather than a control that cannot work.
        show(ui(audience = emptyList()))

        composeTestRule.onNodeWithTag("trip.share.title").assertDoesNotExist()
        composeTestRule.onNodeWithTag("trip.destination").assertIsDisplayed()
    }
}
