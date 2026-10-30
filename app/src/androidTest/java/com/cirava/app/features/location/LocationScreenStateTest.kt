package com.cirava.app.features.location

import com.cirava.app.testing.openTab
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.location.LocationPermissionStatus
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Clock

/**
 * The Truth-in-Location screen on hardware, driven by the real engine. The test never
 * grants itself permission: it reads the device's real state and asserts the screen
 * says exactly that. Run it under each configuration (TESTING.md) and every branch
 * gets exercised on real Android. Each run writes a screenshot of the state it saw.
 */
class LocationScreenStateTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val clock = Clock.systemUTC()
    private val me = AccountId("acct_me")
    private lateinit var location: TestLocation.Stack
    private lateinit var circles: TestCircles.Stack

    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    private val realPermission: LocationPermissionStatus
        get() = when {
            granted(Manifest.permission.ACCESS_FINE_LOCATION) -> LocationPermissionStatus.Precise
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> LocationPermissionStatus.Approximate
            else -> LocationPermissionStatus.NotGranted
        }
    private val realServices: Boolean get() = context.getSystemService(LocationManager::class.java).isLocationEnabled

    @Before
    fun launchOnLocationScreen() {
        val identity = TestIdentity.authenticated(me, clock.instant())
        circles = TestCircles.stack(identity, clock)
        location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        val mapStack = TestMap.stack(context, identity, clock, location, circles.repository)
        val sessionState = identity.sessionState.value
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
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithText("Your location").performClick()
        composeTestRule.onNodeWithText("Who may see this").assertIsDisplayed()
    }

    private fun waitForText(text: String, timeoutMillis: Long = 5_000) {
        composeTestRule.waitUntil(timeoutMillis) {
            composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForDescription(text: String, timeoutMillis: Long = 5_000) {
        composeTestRule.waitUntil(timeoutMillis) {
            composeTestRule.onAllNodes(hasContentDescription(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun screenshot(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun screenTellsTheTruthAboutTheRealSystemState() {
        val permission = realPermission
        val services = realServices
        println("CIRAVA-LOCATION screen permission=$permission services=$services")

        when {
            permission == LocationPermissionStatus.NotGranted -> {
                composeTestRule.onNodeWithText("Cirava doesn't have location access").assertIsDisplayed()
                composeTestRule.onNodeWithText("Allow location access").assertIsDisplayed()
                // Nothing is collected and nothing is registered while denied.
                assertEquals(0, location.dataSource.activeListeners.get())
                screenshot("permission-required")
            }
            !services -> {
                composeTestRule.onNodeWithText("Location is turned off on this phone").assertIsDisplayed()
                composeTestRule.onNodeWithText("Open location settings").assertIsDisplayed()
                assertEquals(0, location.dataSource.activeListeners.get())
                screenshot("services-disabled")
            }
            else -> {
                composeTestRule.onNodeWithText("Not collecting location").assertIsDisplayed()
                assertEquals(0, location.dataSource.activeListeners.get())
                screenshot("idle")

                composeTestRule.onNodeWithText("Start").performScrollTo().performClick()
                composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 1 }

                if (permission == LocationPermissionStatus.Precise) {
                    // Wait for a real fix, then the screen must name precise + accuracy + age.
                    waitForText("Precise location", timeoutMillis = 90_000)
                    waitForText("Source not reported")
                    // Badge and indicator expose merged descriptions, not text (screen-reader nodes).
                    waitForDescription("Precise, within")
                    waitForDescription("updated ")
                    composeTestRule.onAllNodes(hasText("Approximate location")).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
                    screenshot("positioned-precise")
                    val telemetry = location.repository.state.value.telemetry
                    println("CIRAVA-LOCATION telemetry=$telemetry")
                } else {
                    // Approximate updates are throttled by the platform; the honest states
                    // here are "getting a fix", "last known" or an approximate position —
                    // never "Precise location".
                    composeTestRule.waitUntil(5_000) {
                        listOf("Getting a fix…", "Last known position", "Approximate location").any {
                            composeTestRule.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty()
                        }
                    }
                    assertTrue(composeTestRule.onAllNodes(hasText("Precise location")).fetchSemanticsNodes().isEmpty())
                    screenshot("approximate")
                }

                composeTestRule.onNodeWithText("Stop").performScrollTo().performClick()
                composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 0 }
                composeTestRule.onNodeWithText("Not collecting location").assertIsDisplayed()
            }
        }

        // The consent answer is real and, with one local account, honestly "no one". (The cloud section's
        // own words are LocationCloudDeviceTest's; this screen has no cloud host.)
        composeTestRule.onNodeWithText("Not sharing").assertIsDisplayed()
        composeTestRule.onNodeWithText("No one. Being in a circle never shares your location by itself — sharing is a separate choice you make per person.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun collectionFollowsTheScreenLifecycle() {
        if (realPermission == LocationPermissionStatus.NotGranted || !realServices) {
            println("CIRAVA-LOCATION lifecycle branch=not-run (permission=$realPermission services=$realServices)")
            return
        }
        composeTestRule.onNodeWithText("Start").performScrollTo().performClick()
        composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 1 }

        // Leaving the foreground releases the platform listener…
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 0 }

        // …and coming back restarts it only because the person had started it.
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 1 }
        println("CIRAVA-LOCATION lifecycle stop/resume verified")

        composeTestRule.onNodeWithText("Stop").performScrollTo().performClick()
        composeTestRule.waitUntil(5_000) { location.dataSource.activeListeners.get() == 0 }
    }

    @Test
    fun whoCanSeeMe_reflectsARealGrant_notMembership() {
        // Seed the second member and the grant through the real services — the only way
        // in, since there are no share controls in the UI yet.
        val sara = AccountId("acct_sara")
        runBlocking {
            val created = circles.circles.create(me, "Family", CircleKind.Permanent).getOrNull()!!
            val inv = circles.invitations.create(me, created.id, recipient = sara).getOrNull()!!
            assertTrue(circles.invitations.accept(sara, inv.token).isOk)
            // Membership alone: still no one.
            assertTrue(circles.sharing.whoCanSeeMe(me).first().isEmpty())
            assertTrue(circles.sharing.grant(me, created.id, sara).isOk)
        }
        waitForText("1 person can see you")
        composeTestRule.onNodeWithText("Sharing").assertIsDisplayed()
        waitForText("Member acct_s — allowed because you chose to share it")
        screenshot("who-can-see-me")
    }
}
