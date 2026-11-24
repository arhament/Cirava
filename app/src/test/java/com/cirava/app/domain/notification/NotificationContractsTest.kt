package com.cirava.app.domain.notification

import com.cirava.app.testing.en
import com.cirava.app.data.notification.NotificationPreferencesCodec
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.event.SessionEndReason
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetySessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime

/** Targets, templates and the preferences codec: the contracts other layers rely on. */
class NotificationContractsTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara_secret")
    private val circle = CircleId("c1-secret-id")

    private fun event(kind: EventKind, category: EventCategory = EventCategory.Circle, priority: EventPriority = EventPriority.Normal, actor: AccountId? = sara) =
        CiravaEvent(EventId("e"), now, category, priority, me, if (category == EventCategory.Security) null else actor, if (category == EventCategory.Security) null else circle, kind)

    // ---- targets ---------------------------------------------------------------------

    @Test
    fun `targets round-trip through two strings and garbage decodes to nothing`() {
        val targets = listOf(
            NotificationTarget.OpenCircle(CircleId("abc")), NotificationTarget.OpenLocationSharing,
            NotificationTarget.OpenSession, NotificationTarget.OpenNotificationSettings,
            NotificationTarget.OpenSafety, NotificationTarget.OpenSafetyAlert(SafetyAlertId("alert-1")), NotificationTarget.OpenDriving,
            NotificationTarget.OpenConversation(ConversationId("conv-1")), NotificationTarget.OpenPlanner,
            NotificationTarget.OpenGathering(com.cirava.app.domain.planner.GatheringId("g-1")),
            NotificationTarget.OpenAnnouncements(CircleId("abc")), NotificationTarget.OpenEmergencyContacts,
            NotificationTarget.OpenAutomations
        )
        targets.forEach { t ->
            val (type, id) = NotificationTargetCodec.encode(t)
            assertEquals(t, NotificationTargetCodec.decode(type, id))
        }
        assertNull(NotificationTargetCodec.decode("bogus", "x"))
        assertNull(NotificationTargetCodec.decode("announcements", " "))
        assertNull(NotificationTargetCodec.decode("circle", null))
        assertNull(NotificationTargetCodec.decode("circle", " "))
        assertNull(NotificationTargetCodec.decode("safety-alert", null))
        assertNull(NotificationTargetCodec.decode("safety-alert", ""))
        assertNull(NotificationTargetCodec.decode("conversation", null))
        assertNull(NotificationTargetCodec.decode("conversation", ""))
        assertEquals("conversation", NotificationTargetCodec.encode(NotificationTarget.OpenConversation(ConversationId("x"))).first)
        assertNull(NotificationTargetCodec.decode(null, null))
    }

    @Test
    fun `each category leads to its own screen`() {
        assertEquals(NotificationTarget.OpenCircle(circle), NotificationTemplates.targetFor(event(EventKind.MemberJoined)))
        assertEquals(NotificationTarget.OpenLocationSharing, NotificationTemplates.targetFor(event(EventKind.LocationShareGranted, EventCategory.Location, EventPriority.Important)))
        assertEquals(NotificationTarget.OpenSession, NotificationTemplates.targetFor(event(EventKind.SessionEnded(SessionEndReason.Expired), EventCategory.Security, EventPriority.Important)))
        // An alert leads to itself (re-authorized on tap); routine safety activity leads to the safety home.
        assertEquals(NotificationTarget.OpenSafetyAlert(SafetyAlertId("a1")), NotificationTemplates.targetFor(event(EventKind.HelpRequested(SafetyAlertId("a1")), EventCategory.Safety, EventPriority.Urgent)))
        assertEquals(NotificationTarget.OpenSafetyAlert(SafetyAlertId("a1")), NotificationTemplates.targetFor(event(EventKind.CheckInMissed(SafetyAlertId("a1")), EventCategory.Safety, EventPriority.Important, actor = null)))
        assertEquals(NotificationTarget.OpenSafety, NotificationTemplates.targetFor(event(EventKind.SafetySessionStarted(SafetySessionId("s1")), EventCategory.Safety, EventPriority.Normal)))
        // The lock screen distinguishes an alert from routine safety activity, and names nothing either way.
        assertEquals("A safety alert needs your attention", NotificationTemplates.publicText(EventCategory.Safety, EventPriority.Urgent).en())
        assertEquals("Safety activity in one of your circles", NotificationTemplates.publicText(EventCategory.Safety, EventPriority.Normal).en())
        assertEquals(NotificationTarget.OpenDriving, NotificationTemplates.targetFor(event(EventKind.DrivingStarted(DrivingSessionId("d1")), EventCategory.Driving, EventPriority.Normal)))
        assertEquals(NotificationChannelKind.General, NotificationTemplates.channelFor(event(EventKind.DrivingStarted(DrivingSessionId("d1")), EventCategory.Driving, EventPriority.Normal)))
        assertEquals("Driving activity in one of your circles", NotificationTemplates.publicText(EventCategory.Driving).en())
        // A message leads to its conversation (re-authorized on tap), on the general channel, and the lock screen says only that a message came.
        val message = event(EventKind.MessageReceived(ConversationId("conv-1"), MessageId("m-1")), EventCategory.Messaging, EventPriority.Normal)
        assertEquals(NotificationTarget.OpenConversation(ConversationId("conv-1")), NotificationTemplates.targetFor(message))
        assertEquals(NotificationChannelKind.General, NotificationTemplates.channelFor(message))
        assertEquals("New Cirava message", NotificationTemplates.publicText(EventCategory.Messaging).en())
        assertEquals(NotificationTarget.OpenConversation(ConversationId("conv-1")), NotificationTemplates.targetFor(event(EventKind.ConversationStarted(ConversationId("conv-1")), EventCategory.Messaging, EventPriority.Informational)))
    }

    // ---- channels ------------------------------------------------------------------

    @Test
    fun `channel follows product meaning, never a producer's wish`() {
        assertEquals(NotificationChannelKind.General, NotificationTemplates.channelFor(event(EventKind.MemberJoined)))
        assertEquals(NotificationChannelKind.Important, NotificationTemplates.channelFor(event(EventKind.RemovedFromCircle, priority = EventPriority.Important)))
        assertEquals(NotificationChannelKind.Security, NotificationTemplates.channelFor(event(EventKind.SessionEnded(SessionEndReason.Revoked), EventCategory.Security, EventPriority.Important)))
        assertEquals(NotificationChannelKind.Safety, NotificationTemplates.channelFor(event(EventKind.HelpRequested(SafetyAlertId("a1")), EventCategory.Safety, EventPriority.Urgent)))
        assertEquals(NotificationChannelKind.Safety, NotificationTemplates.channelFor(event(EventKind.CheckInMissed(SafetyAlertId("a1")), EventCategory.Safety, EventPriority.Important)))
        // Routine safety activity is circle activity; only alerts get the safety channel.
        assertEquals(NotificationChannelKind.General, NotificationTemplates.channelFor(event(EventKind.SafetySessionStarted(SafetySessionId("s1")), EventCategory.Safety, EventPriority.Normal)))
        assertEquals(4, NotificationChannelKind.entries.size)
    }

    // ---- privacy -------------------------------------------------------------------

    @Test
    fun `no template ever names a person, an id, a place or a secret`() {
        val kinds = listOf(
            EventKind.InvitationReceived, EventKind.MemberJoined, EventKind.MembershipConfirmed, EventKind.MemberLeft,
            EventKind.RoleChanged(Role.Member, Role.Admin), EventKind.OwnershipReceived, EventKind.RemovedFromCircle,
            EventKind.CircleDissolved, EventKind.CircleExpired
        ).map { event(it) } + listOf(
            event(EventKind.LocationShareGranted, EventCategory.Location, EventPriority.Important),
            event(EventKind.LocationShareRevoked, EventCategory.Location, EventPriority.Important),
            event(EventKind.SessionEnded(SessionEndReason.Expired), EventCategory.Security, EventPriority.Important),
            event(EventKind.SessionEnded(SessionEndReason.Revoked), EventCategory.Security, EventPriority.Important),
            event(EventKind.SafetySessionStarted(SafetySessionId("s-1")), EventCategory.Safety, EventPriority.Normal),
            event(EventKind.SafetySessionCompleted(SafetySessionId("s-1")), EventCategory.Safety, EventPriority.Informational),
            event(EventKind.SafetySessionCancelled(SafetySessionId("s-1")), EventCategory.Safety, EventPriority.Informational),
            event(EventKind.CheckInMissed(SafetyAlertId("a-1")), EventCategory.Safety, EventPriority.Urgent),
            event(EventKind.CheckInMissed(SafetyAlertId("a-1")), EventCategory.Safety, EventPriority.Important, actor = null),
            event(EventKind.HelpRequested(SafetyAlertId("a-1")), EventCategory.Safety, EventPriority.Urgent),
            event(EventKind.SafetyAlertAcknowledged(SafetyAlertId("a-1")), EventCategory.Safety, EventPriority.Important),
            event(EventKind.SafetyAlertResolved(SafetyAlertId("a-1")), EventCategory.Safety, EventPriority.Normal),
            event(EventKind.DrivingStarted(DrivingSessionId("d-1")), EventCategory.Driving, EventPriority.Normal),
            event(EventKind.DrivingEnded(DrivingSessionId("d-1")), EventCategory.Driving, EventPriority.Informational),
            event(EventKind.MessageReceived(ConversationId("conv-1"), MessageId("m-1")), EventCategory.Messaging, EventPriority.Normal),
            event(EventKind.ConversationStarted(ConversationId("conv-1")), EventCategory.Messaging, EventPriority.Informational),
            // A private conversation names no circle at all.
            CiravaEvent(EventId("e"), now, EventCategory.Messaging, EventPriority.Normal, me, sara, null, EventKind.MessageReceived(ConversationId("conv-1"), MessageId("m-1")))
        )
        val forbidden = listOf("acct_", "secret", "c1-", "tok_", "http", "°", "latitude", "s-1", "a-1", "d-1", "conv-", "m-1", "km", "m/s", " min")
        kinds.forEach { e ->
            val n = NotificationTemplates.render(e, "Family", "circle:c1")
            val texts = listOf(n.title.en(), n.text.en(), n.publicText.en())
            texts.forEach { t -> forbidden.forEach { f -> assertFalse("'$f' in '$t'", t.contains(f, ignoreCase = true)) } }
            // The lock-screen text never carries the circle's name either.
            assertFalse(n.publicText.en().contains("Family"))
            assertTrue(n.title.en().isNotBlank() && n.text.en().isNotBlank())
        }
    }

    @Test
    fun `a missing circle name degrades to a phrase, not a blank`() {
        val n = NotificationTemplates.render(event(EventKind.MemberJoined), null, null)
        assertEquals("Someone joined a circle", n.title.en())
        assertEquals("3 updates in a circle", NotificationTemplates.groupSummary(3, null).en())
        val direct = CiravaEvent(EventId("e"), now, EventCategory.Messaging, EventPriority.Normal, me, sara, null, EventKind.MessageReceived(ConversationId("conv-1"), MessageId("m-1")))
        assertEquals("In a private conversation.", NotificationTemplates.render(direct, null, null).text.en())
        assertEquals("In a circle.", NotificationTemplates.render(event(EventKind.MessageReceived(ConversationId("conv-1"), MessageId("m-1")), EventCategory.Messaging), null, null).text.en())
    }

    // ---- preferences codec ---------------------------------------------------------

    @Test
    fun `preferences round-trip and anything malformed falls back to the defaults`() {
        val p = NotificationPreferences(
            circleEnabled = false, locationEnabled = true, safetyEnabled = false, drivingEnabled = false, messagingEnabled = false,
            quiet = QuietPeriod(enabled = true, days = setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), start = LocalTime.of(21, 30), end = LocalTime.of(6, 45))
        )
        assertEquals(p, NotificationPreferencesCodec.decode(NotificationPreferencesCodec.encode(p)))
        assertTrue(NotificationPreferencesCodec.encode(p).startsWith("v5|"))
        // Older records still decode, with the switches they lack at their defaults.
        val quietMonday = QuietPeriod(true, setOf(DayOfWeek.MONDAY), LocalTime.of(22, 0), LocalTime.of(7, 0))
        assertEquals(
            NotificationPreferences(circleEnabled = false, locationEnabled = true, safetyEnabled = true, drivingEnabled = true, quiet = quietMonday),
            NotificationPreferencesCodec.decode("v1|false|true|true|1|22:00|07:00")
        )
        assertEquals(
            NotificationPreferences(circleEnabled = false, locationEnabled = true, safetyEnabled = false, drivingEnabled = true, quiet = quietMonday),
            NotificationPreferencesCodec.decode("v2|false|true|false|true|1|22:00|07:00")
        )
        // A v3 record (no messaging switch) keeps every switch it had; messaging defaults on.
        assertEquals(
            NotificationPreferences(circleEnabled = false, locationEnabled = true, safetyEnabled = false, drivingEnabled = false, messagingEnabled = true, quiet = quietMonday),
            NotificationPreferencesCodec.decode("v3|false|true|false|false|true|1|22:00|07:00")
        )
        // A v4 record (no planner switch) keeps every switch it had; planner defaults on. Somebody
        // who turned driving notifications off must not get them back because an unrelated switch
        // was added in a later version.
        assertEquals(
            NotificationPreferences(
                circleEnabled = false, locationEnabled = true, safetyEnabled = false,
                drivingEnabled = false, messagingEnabled = false, plannerEnabled = true, quiet = quietMonday
            ),
            NotificationPreferencesCodec.decode("v4|false|true|false|false|false|true|1|22:00|07:00")
        )
        // A record whose version and field count disagree is malformed: defaults, never a shifted read.
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v3|false|true|true|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v5|false|true|false|false|true|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode(null))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v0|true|true|false|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v1|maybe|true|false|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v5|true|true|true|true|true|true|true|9|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v5|true|true|true|true|true|true|true|1|22:00|22:00"))
        // A future version this build does not know decodes to the defaults rather than a guess.
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v6|true|true|true|true|true|true|true|true|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("garbage"))
    }
}
