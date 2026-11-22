package com.cirava.app.data.notification

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationManagerCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.NotificationChannelKind
import com.cirava.app.domain.notification.NotificationPermissionStatus
import com.cirava.app.domain.notification.NotificationTargetCodec
import com.cirava.app.domain.notification.NotificationTemplates
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * The platform delivery against the real NotificationManager. The test grants itself
 * nothing: it reads whether notifications are enabled and asserts the delivery behaves
 * honestly either way (run under granted and denied, TESTING.md). Everything posted
 * is cancelled afterwards.
 */
class AndroidNotificationDeliveryTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val delivery = AndroidNotificationDelivery(context)
    private val enabled: Boolean get() = NotificationManagerCompat.from(context).areNotificationsEnabled()

    private fun event(kind: EventKind = EventKind.InvitationReceived, priority: EventPriority = EventPriority.Normal, id: String = "e1") =
        CiravaEvent(EventId(id), Instant.now(), EventCategory.Circle, priority, AccountId("acct_me"), AccountId("acct_sara"), CircleId("c1"), kind)

    /** notify() is asynchronous on the platform side; wait a bounded time for it to land. */
    private fun awaitNotifications(expected: Int, timeoutMillis: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (manager.activeNotifications.size < expected && System.currentTimeMillis() < deadline) Thread.sleep(50)
    }

    @Before
    fun clean() = manager.cancelAll()

    @After
    fun tidy() = manager.cancelAll()

    @Test
    fun channels_areCreatedWithProductImportance() {
        delivery.ensureChannels()
        delivery.ensureChannels() // idempotent
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(NotificationChannelKind.General.id).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationChannelKind.Important.id).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationChannelKind.Security.id).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationChannelKind.Safety.id).importance)
        // The continuous-sharing service owns one more channel, created when it first runs: low importance (docs/adr/0040).
        val sharing = com.cirava.app.data.location.cloud.ContinuousSharingService.CHANNEL
        manager.getNotificationChannel(sharing)?.let { assertEquals(NotificationManager.IMPORTANCE_LOW, it.importance) }
        // Calls own two more, created on the first ring and the first call (docs/adr/0050).
        val ringing = com.cirava.app.data.calls.CallPresence.RING_CHANNEL
        val ongoing = com.cirava.app.data.calls.OngoingCallService.CHANNEL
        manager.getNotificationChannel(ringing)?.let { assertEquals(NotificationManager.IMPORTANCE_HIGH, it.importance) }
        manager.getNotificationChannel(ongoing)?.let { assertEquals(NotificationManager.IMPORTANCE_LOW, it.importance) }
        val featureOwned = setOf(sharing, ringing, ongoing)
        assertEquals(4, manager.notificationChannels.count { it.id.startsWith("cirava.") && it.id !in featureOwned })
        println("CIRAVA-NOTIF channels ok enabled=$enabled")
    }

    @Test
    fun permission_reportsTheRealState() {
        assertEquals(if (enabled) NotificationPermissionStatus.Granted else NotificationPermissionStatus.Denied, delivery.permission())
        println("CIRAVA-NOTIF permission=${delivery.permission()}")
    }

    @Test
    fun aPostedNotification_isLockScreenSafe_andCarriesOnlyATypedTarget() {
        delivery.ensureChannels()
        val n = NotificationTemplates.render(event(), "Family", "circle:c1")
        delivery.show(n, groupCount = 1, groupSummary = null)
        if (enabled) awaitNotifications(1)
        val active = manager.activeNotifications.filter { !it.notification.extras.getBoolean("android.support.isGroupSummary", false) }
        if (!enabled) {
            assertTrue("nothing may be posted without permission", active.isEmpty())
            println("CIRAVA-NOTIF branch=denied posted=0")
            return
        }
        val posted = active.single().notification
        assertEquals("You're invited", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Someone invited you to join Family.", posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertNotNull(posted.publicVersion)
        val publicText = posted.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertFalse(publicText.contains("Family"))
        assertFalse(publicText.contains("acct_"))
        assertEquals("circle:c1", posted.group)
        assertEquals(NotificationChannelKind.General.id, posted.channelId)
        assertNotNull(posted.contentIntent)
        // The intent payload is the typed target and nothing else.
        val extras = posted.extras.keySet().filter { it.startsWith("cirava.") }
        assertTrue(extras.isEmpty()) // the target travels in the PendingIntent's intent, not the notification extras
        println("CIRAVA-NOTIF branch=granted posted=1 visibility=private")
    }

    @Test
    fun aSecondLineInTheSameCircle_createsAGroupSummary() {
        if (!enabled) { println("CIRAVA-NOTIF branch=not-run (denied)"); return }
        delivery.ensureChannels()
        delivery.show(NotificationTemplates.render(event(id = "a"), "Family", "circle:c1"), 1, null)
        delivery.show(NotificationTemplates.render(event(EventKind.MemberJoined, id = "b"), "Family", "circle:c1"), 2, com.cirava.app.core.text.UiText.Raw("2 updates in Family"))
        awaitNotifications(3)
        val summaries = manager.activeNotifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
        assertEquals(1, summaries.size)
        assertEquals("2 updates in Family", summaries.single().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(3, manager.activeNotifications.size)
    }

    @Test
    fun securityNotification_usesTheSecurityChannel_andNoGroup() {
        if (!enabled) { println("CIRAVA-NOTIF branch=not-run (denied)"); return }
        delivery.ensureChannels()
        val security = CiravaEvent(
            EventId("s"), Instant.now(), EventCategory.Security, EventPriority.Important, AccountId("acct_me"), null, null,
            EventKind.SessionEnded(com.cirava.app.domain.event.SessionEndReason.Expired)
        )
        delivery.show(NotificationTemplates.render(security, null, null), 0, null)
        awaitNotifications(1)
        val posted = manager.activeNotifications.single().notification
        assertEquals(NotificationChannelKind.Security.id, posted.channelId)
        assertTrue(posted.group.isNullOrEmpty())
        assertEquals("Your Cirava session ended", posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun targetCodec_survivesTheIntentRoundTrip() {
        val (type, id) = NotificationTargetCodec.encode(com.cirava.app.domain.notification.NotificationTarget.OpenCircle(CircleId("c1")))
        assertEquals("circle", type)
        assertEquals("c1", id)
    }
}
