package com.cirava.app.features.safety

import com.cirava.app.testing.str
import com.cirava.app.core.text.raw
import com.cirava.app.testing.openTab
import android.app.Notification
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToLog
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyStoreStatus
import com.cirava.app.domain.safety.errorOrNull
import com.cirava.app.domain.safety.getOrNull
import com.cirava.app.testing.MutableClock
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
import java.time.Duration

/**
 * The safety foundation through the real screens on hardware: a check-in started and
 * confirmed; a deadline reached on a moved clock and found by the foreground ticker,
 * raising the subject's own notification; someone else's request for help reaching
 * this person as a real system notification (or none when denied) and as an alert
 * they can acknowledge; an alert that becomes unavailable after removal; the honest
 * store-corrupt state; and the settings persisting.
 */
class SafetyFlowTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val clock = MutableClock()
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val enabled: Boolean get() = NotificationManagerCompat.from(context).areNotificationsEnabled()

    private lateinit var circles: TestCircles.Stack
    private lateinit var notifications: TestNotifications.Stack
    private lateinit var safety: TestSafety.Stack
    private val pendingTargetState = androidx.compose.runtime.mutableStateOf<NotificationTarget?>(null)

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
        safety = TestSafety.stack(identity, clock, circles, notifications.foreground, safetyRepo)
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
            composeTestRule.waitUntil(timeoutMillis) {
                composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            // Evidence first: what was on screen when the wait gave up. Never a retry.
            runCatching { composeTestRule.onRoot().printToLog("CIRAVA-SAFETY-TIMEOUT") }
            runCatching { screenshot("timeout-${text.take(12).replace(Regex("[^A-Za-z]"), "_")}") }
            throw e
        }
    }

    private fun waitForNoText(text: String, timeoutMillis: Long = 5_000) {
        composeTestRule.waitUntil(timeoutMillis) {
            composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty()
        }
    }

/** In-app banners sit over the top of the screen, where header actions are; a person would dismiss them first. */
    private fun dismissBanners() {
        composeTestRule.waitUntil(5_000) {
            notifications.service.inApp.value.forEach { notifications.service.dismissInApp(it.id) }
            composeTestRule.onAllNodes(hasText("Dismiss")).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun openSafety() {
        composeTestRule.openTab("safety")
        waitForText("Alerts stay on this phone for now")
    }

    private fun screenshot(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun withoutACircle_safetyExplainsWhatItNeeds() {
        launch(foreground = true)
        openSafety()
        composeTestRule.onNodeWithText("A check-in needs someone to check on you").assertExists()
        assertTrue(composeTestRule.onAllNodes(hasText("Start a check-in")).fetchSemanticsNodes().isEmpty())
        screenshot("safety-empty")
    }

    @Test
    fun aCheckIn_isStartedThroughTheScreen_shownAsRunning_andCompletedByImOkay() {
        launch(foreground = true)
        familyWith(me, sara)
        openSafety()
        composeTestRule.onNodeWithText("Start a check-in").performClick()
        waitForText("Who should be waiting")
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription("Family, 1 other member")).fetchSemanticsNodes().isNotEmpty() }
        composeTestRule.onNodeWithText("Heading somewhere").performClick()
        composeTestRule.onNodeWithText("Where to (a word or two)").performTextInput("the station")
        composeTestRule.onNodeWithText("Start check-in").performScrollTo().performClick()

        waitForText("Check-in running")
        composeTestRule.onNodeWithText("Heading to the station", substring = true).assertExists()
        waitForText("Ends in 1 h")
        screenshot("safety-active")
        val running = runBlocking { safety.repository.getSessions().single() }
        assertEquals(SafetySessionState.Active, running.state)

        // The circles screen carries one calm line about it.
        composeTestRule.openTab("circles")
        waitForText("Safety: check-in running")
        composeTestRule.onNodeWithText("Safety: check-in running", substring = true).performClick()
        waitForText("Check-in running")

        composeTestRule.onNodeWithText("I'm okay").performClick()
        waitForNoText("Check-in running")
        waitForText("Confirmed okay")
        assertEquals(SafetySessionState.Completed, runBlocking { safety.repository.getSession(running.id)!!.state })
        // My own check-in never notified me: no safety decision at all (the circle-join line is Phase 7's manager rule).
        assertTrue(notifications.service.recentDecisions.value.none { it.event.category == EventCategory.Safety })
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun aDeadlinePassing_whileTheSafetyScreenIsOpen_isFoundByTheTicker_andToldToMe() {
        launch(foreground = true)
        val c = familyWith(me, sara)
        openSafety()
        runBlocking { assertTrue(safety.service.start(me, c.id, com.cirava.app.domain.safety.SafetySessionKind.CheckIn, "Back soon", Duration.ofMinutes(30)).isOk) }
        waitForText("Check-in running")
        waitForText("Ends in 30 min")

        clock.advance(Duration.ofMinutes(31))
        // The foreground ticker re-reads within a second; the miss is recorded and told to me in-app (I am looking).
        waitForText("You didn't confirm in time")
        val alert = runBlocking { safety.repository.getAlerts().single() }
        assertEquals(SafetyAlertState.Open, alert.state)
        val session = runBlocking { safety.repository.getSessions().single() }
        assertEquals(SafetySessionState.Missed, session.state)
        composeTestRule.waitUntil(5_000) { notifications.service.inApp.value.any { it.title.str() == "Your check-in time passed" } }
        assertEquals(0, manager.activeNotifications.size)
        screenshot("safety-missed")

        // A late "I'm okay" resolves the alert; the session stays missed.
        composeTestRule.onNode(hasText("I'm okay")).performClick()
        waitForText("Resolved — confirmed okay")
        assertEquals(SafetyAlertState.Resolved, runBlocking { safety.repository.getAlert(alert.id)!!.state })
        assertEquals(SafetySessionState.Missed, runBlocking { safety.repository.getSession(session.id)!!.state })
    }

    @Test
    fun someoneAskingForHelp_inTheBackground_isARealUrgentNotification_andAnAlertICanAcknowledge() {
        launch(foreground = false)
        val c = familyWith(sara, me)
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.isNotEmpty() }
        manager.cancelAll()
        val alert = runBlocking { safety.service.requestHelp(sara, c.id).getOrNull()!! }
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.first().event.kind is com.cirava.app.domain.event.EventKind.HelpRequested }
        if (enabled) composeTestRule.waitUntil(5_000) { manager.activeNotifications.isNotEmpty() }
        val posted = manager.activeNotifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
        if (enabled) {
            assertEquals(1, posted.size)
            val n = posted.single().notification
            assertEquals("cirava.safety", n.channelId)
            assertEquals("Someone asked for help", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            assertEquals("A safety alert needs your attention", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            println("CIRAVA-SAFETY help posted=1 channel=${n.channelId}")
        } else {
            assertTrue(posted.isEmpty())
            println("CIRAVA-SAFETY help posted=0 (denied)")
        }

        // Tapping it: the target is re-authorized and the alert opens with the honest delivery line.
        notifications.foreground.set(true)
        pendingTargetState.value = NotificationTarget.OpenSafetyAlert(alert.id)
        waitForText("Someone in Family asked for help")
        composeTestRule.onNodeWithText("No remote delivery yet").assertExists()
        screenshot("safety-alert")
        composeTestRule.onNodeWithText("I've seen this").performClick()
        waitForText("You've acknowledged this.")
        assertEquals(SafetyAlertState.Acknowledged, runBlocking { safety.repository.getAlert(alert.id)!!.state })

        // Removed from the circle, the same target is unavailable and shows nothing.
        runBlocking { assertTrue(MembershipService(circles.repository, CircleAuthorization(circles.repository, clock), clock).remove(sara, c.id, me).isOk) }
        pendingTargetState.value = NotificationTarget.OpenSafetyAlert(alert.id)
        waitForText("This isn't available to you any more")
        assertTrue(composeTestRule.onAllNodes(hasText("asked for help", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun askingForHelp_takesTwoDeliberateSteps_andSaysItStaysOnThisPhone() {
        launch(foreground = true)
        val c = familyWith(me, sara)
        openSafety()
        composeTestRule.onNodeWithText("Ask for help").performClick()
        waitForText("Ask for help?")
        assertTrue(runBlocking { safety.repository.getAlerts() }.isEmpty())
        composeTestRule.onNodeWithText("Not now").performClick()
        assertTrue(runBlocking { safety.repository.getAlerts() }.isEmpty())
        composeTestRule.onNodeWithText("Ask for help").performClick()
        composeTestRule.onNodeWithText("Yes, ask for help").performClick()
        waitForText("You asked Family for help")
        val alert = runBlocking { safety.repository.getAlerts().single() }
        assertEquals(c.id, alert.audience)
        composeTestRule.onNodeWithText("1 person in the circle", substring = true).assertExists()
        composeTestRule.onNodeWithText("not reachable from this phone", substring = true).assertExists()
        screenshot("safety-help")
    }

    @Test
    fun aCorruptStore_isSaidPlainly_andCanBeReset() {
        launch(foreground = true)
        familyWith(me, sara)
        safety.repository.setStatus(SafetyStoreStatus.Corrupt)
        openSafetyExpecting("Safety records can't be read")
        composeTestRule.onNodeWithText("Clear safety records").performClick()
        waitForText("Alerts stay on this phone for now")
        assertEquals(SafetyStoreStatus.Ready, safety.repository.status.value)
    }

    private fun openSafetyExpecting(text: String) {
        composeTestRule.openTab("safety")
        waitForText(text)
    }

    @Test
    fun settings_persistTheDefaults_andExplainTheLimits() {
        launch(foreground = true)
        val c = familyWith(me, sara)
        openSafety()
        dismissBanners()
        composeTestRule.onNodeWithText("Settings").performClick()
        waitForText("Default circle for check-ins")
        composeTestRule.onNodeWithText("Family").performClick()
        composeTestRule.waitUntil(5_000) { safety.preferences.preferences.value.defaultAudience == c.id }
        composeTestRule.onNodeWithText("2 h").performClick()
        composeTestRule.waitUntil(5_000) { safety.preferences.preferences.value.defaultDuration == Duration.ofHours(2) }
        composeTestRule.onNodeWithText("Cirava does not contact emergency services", substring = true).performScrollTo().assertExists()
        screenshot("safety-settings")
    }

    // ---- hardening -------------------------------------------------------------------------------

    @Test
    fun withTwoOpenAlerts_theCardsImOkay_resolvesExactlyThatAlert() {
        launch(foreground = true)
        val family = familyWith(sara, me)
        val work = runBlocking {
            val c = circles.circles.create(sara, "Work", CircleKind.Permanent).getOrNull()!!
            val inv = circles.invitations.create(sara, c.id, recipient = me).getOrNull()!!
            assertTrue(circles.invitations.accept(me, inv.token).isOk)
            c
        }
        val first = runBlocking { safety.service.requestHelp(me, family.id).getOrNull()!! }
        clock.advance(Duration.ofSeconds(5))
        val second = runBlocking { safety.service.requestHelp(me, work.id).getOrNull()!! }
        openSafety()
        waitForText("You asked Work for help")
        composeTestRule.onNode(hasText("I'm okay") and hasAnyAncestor(hasContentDescription("You asked Work for help", substring = true))).performClick()
        waitForText("Resolved — confirmed okay")
        assertEquals(SafetyAlertState.Resolved, runBlocking { safety.repository.getAlert(second.id)!!.state })
        assertEquals(SafetyAlertState.Open, runBlocking { safety.repository.getAlert(first.id)!!.state })
        composeTestRule.onNodeWithText("You asked Family for help", substring = true).assertExists()
        screenshot("safety-two-alerts")
    }

    @Test
    fun aSubjectRemovedFromTheCircle_canStillCloseTheirOwnAlert_whileTheAudienceKeepsIt() {
        launch(foreground = true)
        val c = familyWith(sara, me)
        val alert = runBlocking { safety.service.requestHelp(me, c.id).getOrNull()!! }
        runBlocking { assertTrue(MembershipService(circles.repository, CircleAuthorization(circles.repository, clock), clock).remove(sara, c.id, me).isOk) }
        pendingTargetState.value = NotificationTarget.OpenSafetyAlert(alert.id)
        waitForText("You asked Family for help")
        composeTestRule.onNodeWithText("Withdraw").performClick()
        waitForText("Withdrawn at")
        assertEquals(SafetyAlertState.Resolved, runBlocking { safety.repository.getAlert(alert.id)!!.state })
        // Sara is still an active member of the audience circle, so she still sees it — as resolved.
        assertEquals(SafetyAlertState.Resolved, runBlocking { safety.service.alertVisibleTo(sara, alert.id) }!!.state)
        // And I, removed, can no longer start anything against Family.
        assertTrue(runBlocking { safety.service.requestHelp(me, c.id) }.errorOrNull() is com.cirava.app.domain.safety.SafetyError.Denied)
    }
}
