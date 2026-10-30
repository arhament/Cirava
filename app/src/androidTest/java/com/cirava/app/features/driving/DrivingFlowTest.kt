package com.cirava.app.features.driving

import com.cirava.app.testing.openTab
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToLog
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.domain.driving.getOrNull
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.testing.MutableClock
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestDriving
import com.cirava.app.testing.TestAccount
import com.cirava.app.testing.TestMessaging
import com.cirava.app.testing.TestIdentity
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.testing.TestNotifications
import com.cirava.app.testing.TestSafety
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Duration

/**
 * Driving mode through the real screens on hardware, with the evidence engine driven
 * by hand: start → on → what Cirava can see (none, then a minute at vehicle speed,
 * then stale) → end → recent; the honest empty read-out; sharing making someone
 * else's session a notification for me; the corrupt-store state; settings.
 * Coordinates are a public landmark.
 */
class DrivingFlowTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val clock = MutableClock()
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val landmark = Coordinate(48.8584, 2.2945)

    private lateinit var circles: TestCircles.Stack
    private lateinit var notifications: TestNotifications.Stack
    private lateinit var driving: TestDriving.Stack
    private lateinit var fakeLocation: TestDriving.FakeLocation
    private val pendingTargetState = androidx.compose.runtime.mutableStateOf<NotificationTarget?>(null)

    @Before
    fun clean() = manager.cancelAll()

    @After
    fun tidy() = manager.cancelAll()

    private fun launch(foreground: Boolean = true) {
        val identity = TestIdentity.authenticated(me, clock.instant())
        circles = TestCircles.stack(identity, clock)
        val location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        val map = TestMap.stack(context, identity, clock, location, circles.repository)
        val safetyRepo = TestSafety.MemoryRepository()
        fakeLocation = TestDriving.FakeLocation()
        val foreground = com.cirava.app.domain.notification.AppForegroundState().also { it.set(foreground) }
        val safety = TestSafety.stack(identity, clock, circles, foreground, safetyRepo)
        driving = TestDriving.stack(context, identity, clock, circles, fakeLocation, safety.service, foreground)
        val messaging = TestMessaging.stack(identity, clock, circles)
        notifications = TestNotifications.stack(context, identity, clock, circles, foreground = foreground, safety = safetyRepo, driving = driving, messaging = messaging)
        val sessionState = identity.sessionState.value
        composeTestRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeTestRule.setContent {
            CiravaTheme {
                CiravaNavHost(
                    startGraph = CiravaDestinations.Main.GRAPH,
                    sessionState = sessionState,
                    attemptState = AuthAttemptState.Idle,
                    circles = circles.viewModel,
                    location = location.viewModel,
                    map = map.mapViewModel,
                    places = map.placesViewModel,
                    notifications = notifications.viewModel,
                    safety = safety.viewModel,
                    driving = driving.viewModel,
                    messaging = messaging.viewModel,
                    account = TestAccount.host(),
                    onOnboardingFinished = {},
                    onSignOut = {},
                    pendingTarget = pendingTargetState.value,
                    onTargetConsumed = { pendingTargetState.value = null }
                )
            }
        }
        // The app opens on the map; these flows begin from the circles list, as a person would.
        composeTestRule.openTab("circles")
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText("No circles yet")).fetchSemanticsNodes().isNotEmpty() }
        // A tap injected before the new window has input focus is dropped by the system (seen when one test
        // follows another); synchronise on the focus, never on a sleep.
        composeTestRule.waitUntil(5_000) { composeTestRule.activity.hasWindowFocus() }
    }

    private fun familyWith(owner: AccountId, member: AccountId): Circle = runBlocking {
        val c = circles.circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!
        val inv = circles.invitations.create(owner, c.id, recipient = member).getOrNull()!!
        assertTrue(circles.invitations.accept(member, inv.token).isOk)
        c
    }

    private fun waitForText(text: String, timeoutMillis: Long = 5_000) {
        try {
            composeTestRule.waitUntil(timeoutMillis) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            runCatching { composeTestRule.onRoot().printToLog("CIRAVA-DRIVING-TIMEOUT") }
            runCatching { screenshot("timeout-${text.take(12).replace(Regex("[^A-Za-z]"), "_")}") }
            throw e
        }
    }

    private fun waitForNoText(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }
    }

/** In-app banners sit over the top of the screen, where header actions are; a person would dismiss them first. */
    private fun dismissBanners() {
        composeTestRule.waitUntil(5_000) {
            notifications.service.inApp.value.forEach { notifications.service.dismissInApp(it.id) }
            composeTestRule.onAllNodes(hasText("Dismiss")).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun openDriving() {
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithText("Driving").performClick()
        waitForText("What Cirava can see right now")
    }

    private fun fix(speed: Float?, ageSeconds: Long = 0, mode: LocationAccuracyMode = LocationAccuracyMode.Precise, mocked: Boolean = false) {
        val at = clock.instant().minusSeconds(ageSeconds)
        fakeLocation.fix(LocationSample(landmark, at, at, 8f, null, speed, null, LocationSource.Gnss, mode, mocked))
    }

    private fun screenshot(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun beforeStarting_theReadOutSaysWhatItCannotTell() {
        launch()
        openDriving()
        composeTestRule.onNodeWithText("Start driving").assertExists()
        composeTestRule.onNodeWithText("Cirava can't tell whether the phone is moving").assertExists()
        composeTestRule.onNodeWithText("No location has been received on this screen yet", substring = true).assertExists()
        assertTrue(composeTestRule.onAllNodes(hasText("End driving")).fetchSemanticsNodes().isEmpty())
        screenshot("driving-idle")
    }

    @Test
    fun drivingMode_startsOnATap_readsAMinuteAtVehicleSpeedAsSustained_thenStaleAsUnknown_andEndsToRecent() {
        launch()
        openDriving()
        composeTestRule.onNodeWithText("Start driving").performClick()
        waitForText("Driving mode on")
        composeTestRule.onNodeWithText("Driving mode is on because you started it").assertExists()
        composeTestRule.onNodeWithText("Private — nobody else can see this").assertExists()

        // A minute of vehicle-speed fixes, five seconds apart on the test clock.
        repeat(13) { i ->
            if (i > 0) clock.advance(Duration.ofSeconds(5))
            fix(speed = 12f)
            composeTestRule.waitUntil(5_000) { driving.service.window.value.size == i + 1 }
        }
        waitForText("The speed has stayed high for over a minute")
        composeTestRule.onNodeWithText("High speed observed for 1 min", substring = true).assertExists()
        screenshot("driving-active")
        // The live read holds every fix; the store is written on the flush cadence (at 0, 30 and 60 s here) and at the end.
        val summary = runBlocking { driving.service.visibleTo(me).active!!.evidence }
        assertEquals(13, summary.sampleCount)
        assertEquals(MovementLevel.Elevated, summary.peakMovement)
        assertEquals(13, runBlocking { driving.repository.get().sessions.single().evidence.sampleCount })

        // Time passes with no new fix: the last one is stale, and the read-out says so instead of claiming speed.
        clock.advance(Duration.ofSeconds(45))
        waitForText("The last location is too old to say anything about now")
        composeTestRule.onNodeWithText("Driving mode is on because you started it").assertExists()

        // Circles carries one calm line; ending is one large button, no dialog.
        composeTestRule.openTab("circles")
        waitForText("Driving mode on since")
        composeTestRule.onNodeWithText("Driving mode on since", substring = true).performClick()
        waitForText("End driving")
        composeTestRule.onNodeWithText("End driving").performClick()
        waitForNoText("Driving mode on")
        waitForText("Start driving")
        composeTestRule.onNodeWithText("Ended", substring = true).performScrollTo().assertExists()
        val stored = runBlocking { driving.repository.get().sessions.single() }
        assertEquals(DrivingSessionState.Completed, stored.state)
        assertEquals(13, stored.evidence.sampleCount)
        // My own session never notified me, and the evidence window is gone with the session.
        assertTrue(notifications.service.recentDecisions.value.none { it.event.category == com.cirava.app.domain.event.EventCategory.Driving })
        assertTrue(driving.service.window.value.isEmpty())
    }

    @Test
    fun mockedAndApproximateFixes_neverBecomeADrivingClaim() {
        launch()
        openDriving()
        composeTestRule.onNodeWithText("Start driving").performClick()
        waitForText("Driving mode on")
        fix(speed = 30f, mocked = true)
        waitForText("The location is marked as mocked, so it isn't used")
        clock.advance(Duration.ofSeconds(5))
        fix(speed = 30f, mode = LocationAccuracyMode.Approximate)
        waitForText("Location is approximate, so movement is only a rough read")
        val summary = runBlocking { driving.service.visibleTo(me).active!!.evidence }
        assertEquals(2, summary.sampleCount)
        assertEquals(0, summary.usableSampleCount)
    }

    @Test
    fun sharingWithACircle_makesSomeoneElsesSession_aNotificationForMe_andPrivateSilencesIt() {
        launch(foreground = true)
        val c = familyWith(sara, me)
        // Sara shares her driving state with Family and starts driving: I see a line in the app.
        runBlocking { assertTrue(driving.service.share(sara, c.id).isOk) }
        val s = runBlocking { driving.service.startSession(sara).getOrNull()!! }
        waitForText("Someone started driving mode")
        composeTestRule.onNode(hasText("Open") and hasAnyAncestor(hasContentDescription("Someone started driving mode", substring = true))).performClick()
        waitForText("What Cirava can see right now")
        screenshot("driving-shared-line")
        runBlocking { driving.service.endSession(sara, s.id) }
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.any { it.event.kind is com.cirava.app.domain.event.EventKind.DrivingEnded } }
        // Private again: the next session says nothing to me.
        runBlocking { assertTrue(driving.service.stopSharing(sara).isOk) }
        val before = notifications.service.recentDecisions.value.size
        runBlocking { driving.service.startSession(sara) }
        composeTestRule.waitForIdle()
        assertEquals(before, notifications.service.recentDecisions.value.size)
    }

    @Test
    fun settings_shareWithACircle_andPhoneUseAwareness_persist_andAreExplained() {
        launch()
        val c = familyWith(me, sara)
        openDriving()
        // Evidence for a sequence-dependent flake: nothing may be running before the person opens settings.
        println("CIRAVA-DRIVING settings-test sessions-before=${runBlocking { driving.repository.get().sessions.size }}")
        dismissBanners()
        composeTestRule.onNodeWithText("Settings").printToLog("CIRAVA-DRIVING-SETTINGS-NODE")
        composeTestRule.onNodeWithText("Settings").performClick()
        waitForText("Share driving state with")
        composeTestRule.onNodeWithText("Family").performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { driving.service.effectiveShare(me) }?.circleId == c.id }
        composeTestRule.onNode(hasContentDescription("Phone use awareness, on")).performClick()
        composeTestRule.waitUntil(5_000) { !runBlocking { driving.repository.get() }.preferences.distractionAwareness }
        composeTestRule.onNodeWithText("Driving mode is not navigation", substring = true).performScrollTo().assertExists()
        screenshot("driving-settings")
        composeTestRule.onNodeWithText("Private").performScrollTo().performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { driving.service.effectiveShare(me) } == null }
    }

    @Test
    fun aCorruptStore_isSaidPlainly_andCanBeReset() {
        launch()
        driving.repository.setStatus(DrivingStoreStatus.Corrupt)
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithText("Driving").performClick()
        waitForText("Driving records can't be read")
        composeTestRule.onNodeWithText("Clear driving records").performClick()
        waitForText("What Cirava can see right now")
        assertEquals(DrivingStoreStatus.Ready, driving.repository.status.value)
    }
}
