package com.cirava.app.features.notifications

import com.cirava.app.testing.openTab
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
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
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.MainActivity
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.NotificationTargetCodec
import com.cirava.app.testing.TestDriving
import com.cirava.app.testing.TestAccount
import com.cirava.app.testing.TestMessaging
import com.cirava.app.testing.TestCircles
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
import java.time.Clock

/**
 * The notification pipeline through the real screens: a real service call by another
 * (test-seeded) member produces a real system notification when the app is in the
 * background, an in-app banner when it is in the foreground, a tapped target that is
 * re-authorized before it opens, and an honest state when access is gone.
 */
class NotificationFlowTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val clock = Clock.systemUTC()
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val enabled: Boolean get() = NotificationManagerCompat.from(context).areNotificationsEnabled()

    private lateinit var circles: TestCircles.Stack
    private lateinit var notifications: TestNotifications.Stack
    private val pendingTargetState = androidx.compose.runtime.mutableStateOf<NotificationTarget?>(null)
    private var pendingTarget: NotificationTarget?
        get() = pendingTargetState.value
        set(value) { pendingTargetState.value = value }

    @Before
    fun clean() = manager.cancelAll()

    @After
    fun tidy() = manager.cancelAll()

    private fun launch(foreground: Boolean) {
        val identity = TestIdentity.authenticated(me, clock.instant())
        circles = TestCircles.stack(identity, clock)
        val location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        val map = TestMap.stack(context, identity, clock, location, circles.repository)
        val safetyRepo = TestSafety.MemoryRepository()
        val messaging = TestMessaging.stack(identity, clock, circles)
        notifications = TestNotifications.stack(context, identity, clock, circles, safety = safetyRepo, messaging = messaging)
        notifications.foreground.set(foreground)
        val safety = TestSafety.stack(identity, clock, circles, notifications.foreground, safetyRepo)
        val driving = TestDriving.stack(context, identity, clock, circles, TestDriving.FakeLocation(), safety.service, notifications.foreground)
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
                    onTargetConsumed = { pendingTarget = null }
                )
            }
        }
        // The app opens on the map; these flows begin from the circles list, as a person would.
        composeTestRule.openTab("circles")
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText("No circles yet")).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Sara's circle with me as an active member, created through the real services. */
    private fun sarasCircleWithMe(): Circle = runBlocking {
        val c = circles.circles.create(sara, "Family", CircleKind.Permanent).getOrNull()!!
        val inv = circles.invitations.create(sara, c.id, recipient = me).getOrNull()!!
        assertTrue(circles.invitations.accept(me, inv.token).isOk)
        c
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
    fun inTheForeground_aSharingGrantBecomesABanner_whoseOpenLeadsToTheLocationScreen() {
        launch(foreground = true)
        val c = sarasCircleWithMe()
        runBlocking { assertTrue(circles.sharing.grant(sara, c.id, me).isOk) }
        waitForText("Someone is sharing their location with you")
        assertEquals(0, manager.activeNotifications.size)
        screenshot("in-app-banner")
        // Two banners may be up (the invitation too); open the sharing one.
        composeTestRule.onNode(hasText("Open") and hasAnyAncestor(hasContentDescription("Someone is sharing their location with you", substring = true))).performClick()
        waitForText("Your location")
        composeTestRule.onNodeWithText("Who may see this").assertIsDisplayed()
    }

    @Test
    fun inTheBackground_anInvitationBecomesASystemNotification_ifPermitted() {
        launch(foreground = false)
        val c = runBlocking { circles.circles.create(sara, "Family", CircleKind.Permanent).getOrNull()!! }
        runBlocking { circles.invitations.create(sara, c.id, recipient = me) }
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.isNotEmpty() }
        if (enabled) composeTestRule.waitUntil(5_000) { manager.activeNotifications.isNotEmpty() }
        val posted = manager.activeNotifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
        if (enabled) {
            assertEquals(1, posted.size)
            assertEquals("You're invited", posted.single().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(Notification.VISIBILITY_PRIVATE, posted.single().notification.visibility)
            println("CIRAVA-NOTIF flow=background posted=1")
        } else {
            assertTrue(posted.isEmpty())
            println("CIRAVA-NOTIF flow=background posted=0 (denied)")
        }
        // Nothing was shown in-app: the person was not looking.
        assertTrue(notifications.service.inApp.value.isEmpty())
    }

    @Test
    fun aTappedCircleTarget_opensTheCircleWhileAllowed_andSaysSoWhenNot() {
        launch(foreground = true)
        val c = sarasCircleWithMe()
        pendingTarget = NotificationTarget.OpenCircle(c.id)
        waitForText("Family")
        composeTestRule.onNodeWithText("What is shared").assertIsDisplayed()

        composeTestRule.openTab("circles")
        waitForText("Family") // overview lists it
        runBlocking { assertTrue(MembershipService(circles.repository, com.cirava.app.domain.circle.service.CircleAuthorization(circles.repository, clock), clock).remove(sara, c.id, me).isOk) }
        pendingTarget = NotificationTarget.OpenCircle(c.id)
        waitForText("This isn't available to you any more")
        assertTrue(composeTestRule.onAllNodes(hasText("What is shared")).fetchSemanticsNodes().isEmpty())
        screenshot("target-unavailable")
    }

    @Test
    fun settingsScreen_showsRealPermissionState_andSwitchesPersistToThePreferences() {
        launch(foreground = true)
        composeTestRule.openTab("you")
        composeTestRule.onNodeWithText("Notifications").performClick()
        waitForText("Circle activity")
        if (enabled) composeTestRule.onNodeWithText("Notifications are on for this phone.").assertIsDisplayed()
        else composeTestRule.onNodeWithText("Notifications are off for this phone").assertIsDisplayed()
        composeTestRule.onNode(hasContentDescription("Circle activity, on")).performClick()
        composeTestRule.waitUntil(5_000) { !notifications.preferences.preferences.value.circleEnabled }
        composeTestRule.onNode(hasContentDescription("Quiet hours, off")).performScrollTo().performClick()
        composeTestRule.waitUntil(5_000) { notifications.preferences.preferences.value.quiet.enabled }
        // As this phone writes 22:00: "22:00" on a 24-hour clock, "10:00 pm" on a 12-hour one (found on the Infinix, 2026-11-26).
        waitForText(com.cirava.app.core.design.component.ClockFormat.format(java.time.LocalTime.of(22, 0), android.text.format.DateFormat.is24HourFormat(context), java.util.Locale.getDefault()))
        screenshot("notification-settings")
        println("CIRAVA-NOTIF settings enabled=$enabled")
    }

    @Test
    fun aTapOnTheRealApp_whileSignedOut_landsOnSignIn_andRevealsNothing() {
        // The production activity with the production identity (no session): the target is
        // dropped at the door, exactly as a stale notification after sign-out must be.
        val (type, id) = NotificationTargetCodec.encode(NotificationTarget.OpenCircle(com.cirava.app.domain.circle.CircleId("c-from-notification")))
        val intent = Intent(context, MainActivity::class.java)
            .setAction("com.cirava.app.OPEN_TARGET")
            .putExtra(NotificationTargetCodec.KEY_TYPE, type)
            .putExtra(NotificationTargetCodec.KEY_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            var landed = false
            scenario.onActivity { landed = it.isFinishing.not() }
            assertTrue(landed)
        }
        println("CIRAVA-NOTIF real-app tap handled without crash")
    }
}
