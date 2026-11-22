package com.cirava.app.features.messaging

import com.cirava.app.testing.str
import com.cirava.app.core.text.raw
import com.cirava.app.testing.openTab
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.printToLog
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.core.navigation.CiravaDestinations
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.RemoteChange
import com.cirava.app.domain.messaging.getOrNull
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.testing.MemoryMessagingRepository
import com.cirava.app.testing.MutableClock
import com.cirava.app.testing.TestCircles
import com.cirava.app.testing.TestDriving
import com.cirava.app.testing.TestIdentity
import com.cirava.app.testing.TestLocation
import com.cirava.app.testing.TestMap
import com.cirava.app.testing.TestAccount
import com.cirava.app.testing.TestMessaging
import com.cirava.app.testing.TestNotifications
import com.cirava.app.testing.TestSafety
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Messaging through the real screens on hardware: the empty list and the first circle
 * conversation; a send that honestly waits; drafts; unread and read; a private
 * conversation with someone I share a circle with, one per pair, and leaving it; pin,
 * mute, archive and read receipts; being removed; a notification tap; sign-out; the
 * corrupt store. Messages from other people arrive the only way they can: ingested as
 * the backend would hand them over.
 */
class MessagingFlowTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val clock = MutableClock()
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val ali = AccountId("acct_ali")

    private lateinit var identity: TestIdentity
    private lateinit var circles: TestCircles.Stack
    private lateinit var messaging: TestMessaging.Stack
    private lateinit var store: MemoryMessagingRepository
    private lateinit var notifications: TestNotifications.Stack
    private val pendingTargetState = androidx.compose.runtime.mutableStateOf<NotificationTarget?>(null)
    private var remoteSeq = 500L

    @Before
    fun clean() = manager.cancelAll()

    @After
    fun tidy() = manager.cancelAll()

    private fun launch(foreground: Boolean = true, corrupt: Boolean = false) {
        identity = TestIdentity.authenticated(me, clock.instant())
        circles = TestCircles.stack(identity, clock)
        val location = TestLocation.stack(context, identity, clock, circles.repository, circles.grants)
        val map = TestMap.stack(context, identity, clock, location, circles.repository)
        val safetyRepo = TestSafety.MemoryRepository()
        val foregroundState = com.cirava.app.domain.notification.AppForegroundState().also { it.set(foreground) }
        val safety = TestSafety.stack(identity, clock, circles, foregroundState, safetyRepo)
        val driving = TestDriving.stack(context, identity, clock, circles, TestDriving.FakeLocation(), safety.service, foregroundState)
        store = MemoryMessagingRepository().also { if (corrupt) it.bindFailsWith = MessagingStoreStatus.Corrupt }
        messaging = TestMessaging.stack(identity, clock, circles, repository = store)
        notifications = TestNotifications.stack(context, identity, clock, circles, foreground = foregroundState, safety = safetyRepo, driving = driving, messaging = messaging)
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
        composeTestRule.waitUntil(5_000) { composeTestRule.activity.hasWindowFocus() }
        if (!corrupt) composeTestRule.waitUntil(5_000) { store.status.value == MessagingStoreStatus.Ready }
    }

    private fun circle(owner: AccountId, members: List<AccountId>, name: String = "Family"): Circle = runBlocking {
        val c = circles.circles.create(owner, name, CircleKind.Permanent).getOrNull()!!
        members.forEach { who ->
            val inv = circles.invitations.create(owner, c.id, recipient = who).getOrNull()!!
            assertTrue(circles.invitations.accept(who, inv.token).isOk)
        }
        c
    }

    private fun circleConversation(c: Circle): Conversation = runBlocking { messaging.service.openCircleConversation(me, c.id).getOrNull()!! }

    /** A message from someone else's phone, as the backend would hand it to mine. */
    private fun receive(conversation: ConversationId, sender: AccountId, body: String): MessageId = runBlocking {
        val id = MessageId("rm$remoteSeq")
        messaging.service.ingest(RemoteBatch(listOf(RemoteChange.NewMessage(conversation, remoteSeq++, clock.instant(), id, OperationId("op-${id.value}"), sender, body)), null))
        id
    }

    private fun waitForText(text: String, timeoutMillis: Long = 5_000) {
        try {
            composeTestRule.waitUntil(timeoutMillis) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            runCatching { composeTestRule.onRoot().printToLog("CIRAVA-MESSAGING-TIMEOUT") }
            runCatching { screenshot("timeout-${text.take(12).replace(Regex("[^A-Za-z]"), "_")}") }
            throw e
        }
    }

    private fun waitForNoText(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }
    }

    private fun waitForDescription(text: String) {
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The in-app lines stack over the header; a test that taps the header clears them first, as a person would. */
    private fun dismissBanners() {
        composeTestRule.waitUntil(5_000) {
            notifications.service.inApp.value.forEach { notifications.service.dismissInApp(it.id) }
            composeTestRule.onAllNodes(hasText("Dismiss")).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun openMessages() {
        dismissBanners()
        composeTestRule.openTab("messages")
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodes(hasText(MessagingCopy.EMPTY_LIST_TITLE.str())).fetchSemanticsNodes().isNotEmpty() ||
                composeTestRule.onAllNodes(hasText(MessagingCopy.SYNC_LIMITATION.str())).fetchSemanticsNodes().isNotEmpty() ||
                composeTestRule.onAllNodes(hasText(MessagingCopy.STORE_UNAVAILABLE_TITLE.str())).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun row(title: String) = androidx.compose.ui.test.SemanticsMatcher("row for $title") { it.description()?.startsWith("$title. ") == true }

    private fun openConversation(title: String) {
        dismissBanners()
        composeTestRule.onNode(row(title)).performClick()
        waitForDescription("Send message")
    }

    private fun composer() = composeTestRule.onNode(hasContentDescription("Message") and hasSetTextAction())

    private fun send(text: String) {
        composer().performTextInput(text)
        composeTestRule.onNode(hasContentDescription("Send message")).performClick()
    }

    private fun androidx.compose.ui.semantics.SemanticsNode.description(): String? {
        val key = androidx.compose.ui.semantics.SemanticsProperties.ContentDescription
        return if (config.contains(key)) config[key].firstOrNull() else null
    }

    private fun screenshot(name: String) {
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // ---- list and first conversation --------------------------------------------------------------

    @Test
    fun theEmptyList_offersAStart_andACircleConversation_isCreatedOnFirstTap_onlyOnce() {
        launch()
        circle(me, listOf(sara))
        openMessages()
        composeTestRule.onNodeWithText(MessagingCopy.EMPTY_LIST_TITLE.str()).assertExists()
        screenshot("messaging-empty")
        composeTestRule.onNodeWithText("Start a conversation").performClick()
        waitForText("New conversation")
        composeTestRule.onNode(hasContentDescription("Message Family")).performClick()
        waitForText(MessagingCopy.EMPTY_DETAIL.str())
        composeTestRule.onNodeWithText(MessagingCopy.PRIVATE_LIMITATION.str()).assertExists()
        screenshot("messaging-detail-empty")
        val id = runBlocking { store.getIndex() }.conversations.single().id
        // The same circle again is the same conversation.
        composeTestRule.openTab("messages")
        waitForText(MessagingCopy.SYNC_LIMITATION.str())
        composeTestRule.onNodeWithText("New").performClick()
        waitForText("New conversation")
        composeTestRule.onNode(hasContentDescription("Message Family")).performClick()
        waitForDescription("Send message")
        assertEquals(listOf(id), runBlocking { store.getIndex() }.conversations.map { it.id })
    }

    @Test
    fun aSendWithoutABackend_waitsHonestly_clearsTheDraft_andTheListPreviewsIt() {
        launch()
        val c = circleConversation(circle(me, listOf(sara)))
        openMessages()
        openConversation("Family")
        send("On my way, 10 minutes")
        waitForDescription("You: On my way, 10 minutes")
        composeTestRule.onNodeWithText(MessagingCopy.WAITING.str(), substring = true).assertExists()
        assertTrue(composeTestRule.onAllNodes(hasText(MessagingCopy.SENT.str())).fetchSemanticsNodes().isEmpty())
        assertTrue(composeTestRule.onAllNodes(hasText(MessagingCopy.DELIVERED.str())).fetchSemanticsNodes().isEmpty())
        val stored = runBlocking { store.getConversation(c.id) }!!.messages.single()
        assertEquals(DeliveryState.AwaitingRemote, stored.delivery)
        assertNull(runBlocking { store.getIndex() }.draft(c.id))
        screenshot("messaging-detail-waiting")
        composeTestRule.openTab("messages")
        waitForDescription("Family. You: On my way, 10 minutes · waiting to send")
        screenshot("messaging-list")
    }

    @Test
    fun aDraft_isKeptWhileTyping_survivesLeavingTheScreen_andIsShownInTheList() {
        launch()
        val c = circleConversation(circle(me, listOf(sara)))
        openMessages()
        openConversation("Family")
        composer().performTextInput("half a thought")
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.draft(c.id)?.text == "half a thought" }
        composeTestRule.openTab("messages")
        waitForText(MessagingCopy.SYNC_LIMITATION.str())
        openConversation("Family")
        composer().assert(hasText("half a thought"))
        composer().performTextClearance()
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.draft(c.id) == null }
    }

    // ---- unread and read ---------------------------------------------------------------------------

    @Test
    fun aMessageFromSomeoneElse_isUnreadEverywhere_untilTheConversationIsOpened() {
        launch()
        val c = circleConversation(circle(sara, listOf(me)))
        receive(c.id, sara, "Dinner at 7?")
        // The Messages tab says how many, in words TalkBack reads.
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription("Messages, 1 unread")).fetchSemanticsNodes().isNotEmpty() }
        openMessages()
        waitForDescription("Family. Member acct_s: Dinner at 7?. 1 unread message")
        openConversation("Family")
        waitForText(MessagingCopy.NEW_MESSAGES.str())
        waitForDescription("Member acct_s: Dinner at 7?")
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.readState(c.id)?.lastReadSequence == 0L }
        screenshot("messaging-detail-received")
        composeTestRule.openTab("messages")
        waitForText(MessagingCopy.SYNC_LIMITATION.str())
        assertTrue(composeTestRule.onAllNodes(hasContentDescription("1 unread message", substring = true)).fetchSemanticsNodes().isEmpty())
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription("Messages, 1 unread")).fetchSemanticsNodes().isEmpty() }
        composeTestRule.onNodeWithTag("tab.messages").assertExists()
    }

    // ---- private conversations -------------------------------------------------------------------

    @Test
    fun aPrivateConversation_isOfferedOnlyForCoMembers_isOnePerPair_canBeNamed_andCanBeLeft() {
        launch()
        circle(me, listOf(sara))
        openMessages()
        composeTestRule.onNodeWithText("Start a conversation").performClick()
        waitForText("New conversation")
        composeTestRule.onNode(hasContentDescription("Message Member acct_s")).assertExists()
        assertTrue(composeTestRule.onAllNodes(hasContentDescription("Message Member acct_a")).fetchSemanticsNodes().isEmpty())
        // A name that stays on this phone.
        composeTestRule.onNodeWithText("Name").performClick()
        waitForText("Name on this phone")
        composeTestRule.onNode(hasSetTextAction()).performTextInput("Sara")
        composeTestRule.onNodeWithText("Save").performClick()
        waitForDescription("Message Sara")
        composeTestRule.onNode(hasContentDescription("Message Sara")).performClick()
        waitForText(MessagingCopy.EMPTY_DETAIL.str())
        val direct = runBlocking { store.getIndex() }.conversations.single()
        assertEquals(ConversationKind.Direct, direct.kind)
        assertNull(direct.circleId)
        send("hi")
        waitForDescription("You: hi")
        screenshot("messaging-direct")
        // Asking again is the same conversation.
        composeTestRule.openTab("messages")
        waitForText(MessagingCopy.SYNC_LIMITATION.str())
        composeTestRule.onNodeWithText("New").performClick()
        waitForText("New conversation")
        composeTestRule.onNode(hasContentDescription("Message Sara")).performClick()
        waitForDescription("You: hi")
        assertEquals(1, runBlocking { store.getIndex() }.conversations.size)
        // Leaving removes it from this phone.
        composeTestRule.onNodeWithText("Details").performClick()
        waitForText("A private conversation between the two of you")
        composeTestRule.onNodeWithText("Leave conversation").performScrollTo().performClick()
        waitForText("Leave this conversation?")
        composeTestRule.onNodeWithText("Leave").performClick()
        waitForText(MessagingCopy.EMPTY_LIST_TITLE.str())
        assertNull(runBlocking { store.getConversation(direct.id) })
        assertTrue(runBlocking { store.getIndex() }.directIndex.isEmpty())
    }

    // ---- organisation -------------------------------------------------------------------------------

    @Test
    fun pinMuteArchive_shapeTheList_andReadReceipts_areOffUntilChosen() {
        launch()
        val family = circleConversation(circle(me, listOf(sara)))
        clock.advance(java.time.Duration.ofSeconds(5))
        val work = circleConversation(circle(me, listOf(ali), name = "Work"))
        receive(family.id, sara, "family first")
        clock.advance(java.time.Duration.ofSeconds(5))
        receive(work.id, ali, "work later")
        openMessages()
        // Latest first: Work above Family.
        composeTestRule.waitUntil(5_000) {
            val nodes = composeTestRule.onAllNodes(hasContentDescription("acct_", substring = true)).fetchSemanticsNodes()
            nodes.size == 2 && nodes[0].boundsInRoot.top < nodes[1].boundsInRoot.top && nodes[0].description()?.startsWith("Work") == true
        }
        openConversation("Family")
        composeTestRule.onNodeWithText("Details").performClick()
        waitForText("Everyone who is an active member")
        composeTestRule.onNode(hasContentDescription("Pinned, off")).performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.organization(family.id).pinned }
        composeTestRule.onNode(hasContentDescription("Muted, off")).performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.organization(family.id).muted }
        screenshot("messaging-conversation-settings")
        composeTestRule.onNodeWithText("Back").performClick()
        waitForDescription("Send message")
        composeTestRule.openTab("messages")
        waitForDescription("Family. Member acct_s: family first. Pinned. Muted")
        composeTestRule.waitUntil(5_000) {
            val nodes = composeTestRule.onAllNodes(hasContentDescription("acct_", substring = true)).fetchSemanticsNodes()
            nodes.size == 2 && nodes[0].description()?.startsWith("Family") == true
        }
        // A muted conversation's message is no notification and no unread count.
        val decisionsBefore = notifications.service.recentDecisions.value.size
        receive(family.id, sara, "quiet one")
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.size == decisionsBefore + 1 }
        assertEquals(
            com.cirava.app.domain.notification.NotificationDecision.Suppress(com.cirava.app.domain.notification.DecisionReason.ConversationMuted),
            notifications.service.recentDecisions.value.first().decision
        )
        // Archive Work: it leaves the main list and sits under a fold.
        runBlocking { messaging.service.setOrganization(me, work.id) { it.copy(archived = true) } }
        waitForText("Archived (1)")
        assertTrue(composeTestRule.onAllNodes(row("Work")).fetchSemanticsNodes().isEmpty())
        composeTestRule.onNodeWithText("Archived (1)").performClick()
        waitForDescription("Work. Member acct_a: work later")
        screenshot("messaging-list-organised")
        // Read receipts: off by default, a choice, persisted.
        composeTestRule.onNodeWithText("Settings").performClick()
        waitForText(MessagingCopy.READ_RECEIPTS_TITLE.str())
        assertTrue(!runBlocking { store.getIndex() }.preferences.shareReadReceipts)
        composeTestRule.onNode(hasContentDescription("${MessagingCopy.READ_RECEIPTS_TITLE.str()}, off")).performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { store.getIndex() }.preferences.shareReadReceipts }
        screenshot("messaging-settings")
    }

    // ---- message actions ------------------------------------------------------------------------

    @Test
    fun messageActions_editReactAndRemove_areHonestAboutWhatOtherPhonesKnow() {
        launch()
        val c = circleConversation(circle(me, listOf(sara)))
        val theirs = receive(c.id, sara, "see you at 8")
        openMessages()
        openConversation("Family")
        send("ok see you at 9")
        waitForDescription("You: ok see you at 9")
        // Edit my own.
        composeTestRule.onNode(hasContentDescription("You: ok see you at 9", substring = true)).performTouchInput { longClick() }
        waitForText("Edit")
        composeTestRule.onNodeWithText("Edit").performClick()
        waitForText("Edit message")
        val field = hasSetTextAction() and hasAnyAncestor(isDialog())
        composeTestRule.onNode(field).performTextClearance()
        composeTestRule.onNode(field).performTextInput("ok see you at 8")
        composeTestRule.onNodeWithText("Save").performClick()
        waitForDescription("You: ok see you at 8")
        composeTestRule.onNodeWithText(MessagingCopy.EDITED.str(), substring = true).assertExists()
        // React to theirs.
        composeTestRule.onNode(hasContentDescription("Member acct_s: see you at 8", substring = true)).performTouchInput { longClick() }
        waitForDescription("React 👍")
        composeTestRule.onNode(hasContentDescription("React 👍")).performClick()
        composeTestRule.waitUntil(5_000) { runBlocking { store.getConversation(c.id) }!!.message(theirs)!!.reactions.any { it.accountId == me && it.emoji == "👍" } }
        waitForText("👍")
        screenshot("messaging-actions")
        // Delete for everyone: removed here, honestly pending for other phones.
        composeTestRule.onNode(hasContentDescription("You: ok see you at 8", substring = true)).performTouchInput { longClick() }
        waitForText("Delete for everyone")
        composeTestRule.onNodeWithText("Delete for everyone").performClick()
        waitForText(MessagingCopy.DELETED.str())
        waitForText(MessagingCopy.DELETE_FOR_EVERYONE_NOTE.str())
        assertTrue(runBlocking { store.getConversation(c.id) }!!.outbox.any { it is com.cirava.app.domain.messaging.PendingOperation.DeleteForEveryone })
        // Delete for me: theirs disappears from this phone only.
        composeTestRule.onNode(hasContentDescription("Member acct_s: see you at 8", substring = true)).performTouchInput { longClick() }
        waitForText("Delete for me")
        composeTestRule.onNodeWithText("Delete for me").performClick()
        composeTestRule.waitUntil(5_000) { composeTestRule.onAllNodes(hasContentDescription("Member acct_s: see you at 8", substring = true)).fetchSemanticsNodes().isEmpty() }
        assertEquals(setOf(theirs), runBlocking { store.getConversation(c.id) }!!.hidden)
    }

    // ---- access ends -------------------------------------------------------------------------------

    @Test
    fun beingRemovedFromTheCircle_closesTheOpenConversation_andPurgesItsCache() {
        launch()
        val c = circleConversation(circle(sara, listOf(me)))
        receive(c.id, sara, "before")
        openMessages()
        openConversation("Family")
        waitForDescription("Member acct_s: before")
        runBlocking { assertTrue(circles.members.remove(sara, c.circleId!!, me).isOk) }
        waitForText(MessagingCopy.UNAVAILABLE_TITLE.str())
        screenshot("messaging-unavailable")
        composeTestRule.waitUntil(5_000) { runBlocking { store.getConversation(c.id) } == null }
        // Nothing the backend still sends gets in, and the list is empty.
        receive(c.id, sara, "after")
        assertNull(runBlocking { store.getConversation(c.id) })
        composeTestRule.openTab("messages")
        waitForText(MessagingCopy.EMPTY_LIST_TITLE.str())
    }

    @Test
    fun aNotificationTap_opensTheConversation_andSignOut_wipesEverything() {
        launch(foreground = false)
        val c = circleConversation(circle(sara, listOf(me)))
        receive(c.id, sara, "tap me")
        composeTestRule.waitUntil(5_000) { notifications.service.recentDecisions.value.any { it.event.kind is com.cirava.app.domain.event.EventKind.MessageReceived } }
        val decision = notifications.service.recentDecisions.value.first { it.event.kind is com.cirava.app.domain.event.EventKind.MessageReceived }.decision
        assertTrue(decision.toString(), decision is com.cirava.app.domain.notification.NotificationDecision.DeliverNow)
        composeTestRule.runOnUiThread { pendingTargetState.value = NotificationTarget.OpenConversation(c.id) }
        waitForDescription("Member acct_s: tap me")
        // Sign out: the store is wiped, nothing readable remains, the screen says so.
        runBlocking { identity.signOut() }
        composeTestRule.waitUntil(5_000) { store.status.value == MessagingStoreStatus.NoOwner }
        assertEquals(1, store.wipes)
        assertNull(store.storedRecord(c.id))
        composeTestRule.openTab("messages")
        waitForText("Sign in to see your messages")
        screenshot("messaging-signed-out")
    }

    @Test
    fun aCorruptStore_isSaidPlainly_andCanBeCleared() {
        launch(corrupt = true)
        composeTestRule.waitUntil(5_000) { store.status.value == MessagingStoreStatus.Corrupt }
        openMessages()
        waitForText(MessagingCopy.STORE_UNAVAILABLE_TITLE.str())
        composeTestRule.onNodeWithText(MessagingCopy.STORE_UNAVAILABLE_BODY.str()).assertExists()
        screenshot("messaging-corrupt")
        composeTestRule.onNodeWithText("Clear conversations").performClick()
        waitForText(MessagingCopy.EMPTY_LIST_TITLE.str())
        assertEquals(MessagingStoreStatus.Ready, store.status.value)
    }
}
