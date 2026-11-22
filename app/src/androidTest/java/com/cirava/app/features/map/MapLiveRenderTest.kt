package com.cirava.app.features.map

import com.cirava.app.testing.str
import com.cirava.app.core.text.raw
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.map.CameraMode
import com.cirava.app.domain.map.CameraTarget
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestIdentity
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Clock

/**
 * **Live integration test: needs a real Maps key in `local.properties`.** It is skipped
 * (assumption) on a build without one, so the ordinary suite is unaffected.
 *
 * Proves what a screenshot cannot: the map surface is `FLAG_SECURE`, so `screencap`
 * returns black, and Compose's `captureToImage` does not contain the vendor's tile
 * surface. The Maps SDK's `onMapLoaded` callback, however, fires only once the map has
 * finished rendering — reaching it is the SDK's own statement that tiles are drawn with
 * an accepted key (an unauthorised key never loads and logs an authorisation failure).
 *
 * It then drives the camera with a real touch gesture and asserts the Phase 13 rule
 * that data never overrides a person exploring the map.
 */
class MapLiveRenderTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clock = Clock.systemUTC()
    private val me = AccountId("acct_me")
    private lateinit var mapStack: TestMap.Stack

    @Before fun clean(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }
    @After fun tidy(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }

    private fun launch() {
        val identity = TestIdentity.authenticated(me, clock.instant())
        val circles = TestCircles.stack(identity, clock)
        val location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        mapStack = TestMap.stack(context, identity, clock, location, circles.repository)
        assumeTrue(
            "a real Maps key must be configured in local.properties for the live gate",
            mapStack.mapViewModel.state.value.availability == MapAvailability.Available
        )
        composeTestRule.setContent {
            CiravaTheme {
                MapScreen(map = mapStack.mapViewModel, location = location.viewModel, onOpenCircles = {}, onOpenPlaces = {}, onOpenSearch = null)
            }
        }
    }

    @Test
    fun theMapFinishesRenderingWithTheRealKeyAndTheLoadingCoverClears() {
        launch()
        // onMapLoaded -> mapLoaded: the SDK says the map is drawn. 40 s covers a cold tile fetch.
        composeTestRule.waitUntil(40_000) { mapStack.mapViewModel.state.value.mapLoaded }
        assertTrue(mapStack.mapViewModel.state.value.mapLoaded)
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodes(hasContentDescription("Map")).fetchSemanticsNodes().isNotEmpty()
        }
        // The cover is gone, so the person is looking at tiles rather than at a spinner.
        assertTrue(composeTestRule.onAllNodes(hasText(MapCopy.LOADING.str())).fetchSemanticsNodes().isEmpty())
        assertTrue(composeTestRule.onAllNodes(hasText(MapCopy.SLOW.str())).fetchSemanticsNodes().isEmpty())
        println("CIRAVA-LIVE map loaded=true availability=${mapStack.mapViewModel.state.value.availability}")
    }

    @Test
    fun aRealGestureTakesTheCameraAndNothingGivesItBackUntilRecenter() {
        launch()
        composeTestRule.waitUntil(40_000) { mapStack.mapViewModel.state.value.mapLoaded }
        assertEquals(CameraMode.Follow, mapStack.mapViewModel.state.value.cameraMode)

        // A real drag on the map surface, as a finger would.
        composeTestRule.onNode(hasContentDescription("Map")).performTouchInput { swipeUp(startY = height * 0.45f, endY = height * 0.15f) }
        composeTestRule.waitUntil(10_000) { mapStack.mapViewModel.state.value.cameraMode is CameraMode.Manual }
        assertEquals(CameraTarget.Keep, mapStack.mapViewModel.state.value.camera)

        // Whatever arrives now — a fix for this device, a member's point — the camera stays put.
        mapStack.mapViewModel.state.value.let { before ->
            composeTestRule.mainClock.advanceTimeBy(3_000)
            val after = mapStack.mapViewModel.state.value
            assertTrue("data must not take the camera back", after.cameraMode is CameraMode.Manual)
            assertEquals(CameraTarget.Keep, after.camera)
            assertEquals(before.cameraMode, after.cameraMode)
        }

        // Recenter is the person asking for it back.
        composeTestRule.onNodeWithTag("map.recenter").performClick()
        composeTestRule.waitUntil(5_000) { mapStack.mapViewModel.state.value.cameraMode == CameraMode.Follow }
        assertTrue(mapStack.mapViewModel.state.value.camera is CameraTarget.Point)
        println("CIRAVA-LIVE camera gesture->Manual/Keep, Recenter->Follow")
    }
}
