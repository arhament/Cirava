package com.cirava.app.features.map

import com.cirava.app.testing.str
import com.cirava.app.core.text.raw
import com.cirava.app.testing.openTab
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.data.place.KeystorePlaceRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MemberLocation
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.map.NoMemberLocations
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.testing.TestDriving
import com.cirava.app.testing.TestAccount
import com.cirava.app.testing.TestMessaging
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestIdentity
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.testing.TestNotifications
import com.cirava.app.testing.TestSafety
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant

/**
 * The map and place flows on hardware, driven by the real engine and the real
 * Keystore store. The test reads the build's real map availability and the device's
 * real permission state and asserts the screens say exactly that.
 *
 * The member-marker test supplies its own [MemberLocationSource] — a TEST-ONLY
 * construction, labelled by its account ids — to prove the authorization rule on the
 * real screen. Production binds the source that returns nothing.
 */
class MapScreenStateTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clock = Clock.systemUTC()
    private val me = AccountId("acct_me")

    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    private val realPermission: LocationPermissionStatus
        get() = when {
            granted(Manifest.permission.ACCESS_FINE_LOCATION) -> LocationPermissionStatus.Precise
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> LocationPermissionStatus.Approximate
            else -> LocationPermissionStatus.NotGranted
        }
    private val realServices: Boolean get() = context.getSystemService(LocationManager::class.java).isLocationEnabled

    private lateinit var mapStack: TestMap.Stack
    private var availability: MapAvailability = MapAvailability.NotConfigured

    @Before
    fun clean(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }

    @After
    fun tidy(): Unit = runBlocking { KeystorePlaceRepository(context).reset() }

    private fun launch(members: MemberLocationSource = NoMemberLocations) {
        val identity = TestIdentity.authenticated(me, clock.instant())
        val circles = TestCircles.stack(identity, clock)
        val location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        mapStack = TestMap.stack(context, identity, clock, location, circles.repository, members)
        availability = mapStack.mapViewModel.state.value.availability
        val sessionState = identity.sessionState.value
        // The save-a-place test waits up to 90 s for a real fix; a phone whose screen times out in that
        // wait backgrounds the activity and the test fails for a reason that has nothing to do with Cirava.
        composeTestRule.runOnUiThread { composeTestRule.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Main.GRAPH,
                    sessionState = sessionState,
                    attemptState = AuthAttemptState.Idle,
                    circles = circles.viewModel,
                    location = location.viewModel,
                    map = mapStack.mapViewModel,
                    places = mapStack.placesViewModel,
                    notifications = TestNotifications.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, circles).viewModel,
                    safety = TestSafety.stack(identity, clock, circles, AppForegroundState()).viewModel,
                    driving = TestDriving.stack(InstrumentationRegistry.getInstrumentation().targetContext, identity, clock, circles, TestDriving.FakeLocation(), TestSafety.stack(identity, clock, circles, AppForegroundState()).service, AppForegroundState()).viewModel,
                    messaging = TestMessaging.stack(identity, clock, circles).viewModel,
                    account = TestAccount.host(),
                    onOnboardingFinished = {},
                    onSignOut = {}
                )
            }
        }
        composeTestRule.openTab("map")
        composeTestRule.onNodeWithText("On this map").assertIsDisplayed()
        println("CIRAVA-MAP availability=$availability permission=$realPermission services=$realServices")
    }

    private fun waitForText(text: String, timeoutMillis: Long = 5_000) {
        composeTestRule.waitUntil(timeoutMillis) {
            composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun screenshot(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun mapScreen_isHonestAboutConfigurationAndLocation() {
        launch()
        when (availability) {
            MapAvailability.NotConfigured -> composeTestRule.onNodeWithText("Map isn't configured on this build").assertIsDisplayed()
            MapAvailability.Available -> composeTestRule.onAllNodes(hasText("Map isn't configured on this build")).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        }
        // Whatever the canvas, the truth card mirrors the location screen's state.
        val headline = mapStack.mapViewModel.state.value.own.headline.str()
        composeTestRule.onNodeWithText(headline).assertIsDisplayed()
        composeTestRule.onNodeWithText("Nothing yet — no position and no saved places.").performScrollTo().assertIsDisplayed()
        // No backend on this stack: the people section says so instead of showing an empty list.
        composeTestRule.onNodeWithText(com.cirava.app.features.map.MapCopy.NO_BACKEND.str()).performScrollTo().assertIsDisplayed()
        screenshot("map-${availability.name.lowercase()}")
    }

    @Test
    fun savePlaceFromPosition_thenRenameAndDelete_persistingAcrossInstances() {
        launch()
        if (realPermission == LocationPermissionStatus.NotGranted || !realServices) {
            println("CIRAVA-MAP branch=not-run (permission=$realPermission services=$realServices)")
            return
        }
        composeTestRule.onNodeWithText("Show my location").performScrollTo().performClick()
        // A position: the own marker appears in the accessible list and the non-map create path opens.
        waitForText("Your location, updated", timeoutMillis = 90_000)
        composeTestRule.onNodeWithText("Save here as a place").performScrollTo().performClick()

        composeTestRule.onNodeWithText("New place").assertIsDisplayed()
        composeTestRule.onNodeWithText("Save place").assertIsNotEnabled()
        composeTestRule.onNodeWithText("Name").performTextInput("Home")
        composeTestRule.onNodeWithText("Save place").performClick()

        waitForText("Private — only you · Added by you")
        composeTestRule.onNodeWithText("Name").performTextClearance()
        composeTestRule.onNodeWithText("Name").performTextInput("Home base")
        composeTestRule.onNodeWithText("Rename").performClick()
        waitForText("Home base")

        // Persisted: a new repository instance reads it back.
        val stored = runBlocking { KeystorePlaceRepository(context).observePlacesFor(me).first() }
        assertEquals(listOf("Home base"), stored.map { it.name })
        screenshot("place-detail")

        composeTestRule.onNodeWithText("Delete place").performScrollTo().performClick()
        // Deleting asks first now; the dialog's own button carries it out.
        composeTestRule.onNodeWithTag("place.delete.confirm").performClick()
        // Back on the map; the list confirms the deletion.
        composeTestRule.onNodeWithText("On this map").assertIsDisplayed()
        composeTestRule.onNodeWithText("Places").performClick()
        waitForText("No saved places")
        val after = runBlocking { KeystorePlaceRepository(context).observePlacesFor(me).first() }
        assertTrue(after.isEmpty())
    }

    @Test
    fun placesList_saysSearchIsUnavailable_andIsEmptyHonestly() {
        launch()
        composeTestRule.onNodeWithText("Places").performClick()
        composeTestRule.onNodeWithText("Place search isn't available on this build yet. Add a place by choosing a spot on the map.").assertIsDisplayed()
        composeTestRule.onNodeWithText("No saved places").assertIsDisplayed()
        screenshot("places-empty")
    }

    @Test
    fun memberMarkers_appearOnlyWithAnAllowedDecision() {
        // TEST-ONLY: two fabricated member locations, one granted and one not, to prove
        // the presenter's rule on the real screen. Nothing like this exists in production.
        val now = Instant.now()
        fun presentation(age: String) = LocationPresentationModel(
            headline = "x".raw(), detail = null, remediation = LocationRemediation.StopCollecting,
            coordinate = Coordinate(48.8, 2.3), accuracyRadiusMeters = 30f, accuracyMode = LocationAccuracyMode.Precise,
            freshness = LocationFreshness.Recent, ageLabel = age.raw(), capturedAt = now, source = LocationSource.Unknown,
            isLastKnown = false, isCollecting = true, caveats = emptyList()
        )
        val source = MemberLocationSource {
            flowOf(
                listOf(
                    MemberLocation(AccountId("test_granted"), presentation("2 min ago"), Decision.Allowed(Basis.LocationGrant)),
                    MemberLocation(AccountId("test_denied"), presentation("1 min ago"), Decision.Denied(DenialReason.NoLocationGrant))
                )
            )
        }
        launch(members = source)
        // The row speaks the marker's full description (its accessible twin); the visible line is a short status.
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodes(hasContentDescription("Member test_g, updated 2 min ago, recent, precise, shared with you by their choice.")).fetchSemanticsNodes().isNotEmpty()
        }
        // The denied person is not drawn and has no marker description; they are listed once, with the one
        // reason the viewer may know and nothing else (Phase 13: an absence is explained, never a mystery).
        assertTrue(composeTestRule.onAllNodes(hasText("Member test_d, updated", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(composeTestRule.onAllNodes(hasContentDescription("Member test_d, updated", substring = true)).fetchSemanticsNodes().isEmpty())
        assertEquals(1, composeTestRule.onAllNodes(hasText("Member test_d", substring = true)).fetchSemanticsNodes().size)
        composeTestRule.onNodeWithTag("map.hidden.test_denied").assertTextEquals("Not sharing with you")
        assertTrue(mapStack.mapViewModel.state.value.markers.none { it.account?.value == "test_denied" })
        screenshot("member-marker")
    }
}
