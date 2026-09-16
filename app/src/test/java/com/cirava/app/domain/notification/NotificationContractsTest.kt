package com.cirava.app.domain.notification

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

    private fun event(kind: EventKind, category: EventCategory = EventCategory.Circle, priority: EventPriority = EventPriority.Normal) =
        CiravaEvent(EventId("e"), now, category, priority, me, if (category == EventCategory.Security) null else sara, if (category == EventCategory.Security) null else circle, kind)

    // ---- targets ---------------------------------------------------------------------

    @Test
    fun `targets round-trip through two strings and garbage decodes to nothing`() {
        val targets = listOf(
            NotificationTarget.OpenCircle(CircleId("abc")), NotificationTarget.OpenLocationSharing,
            NotificationTarget.OpenSession, NotificationTarget.OpenNotificationSettings
        )
        targets.forEach { t ->
            val (type, id) = NotificationTargetCodec.encode(t)
            assertEquals(t, NotificationTargetCodec.decode(type, id))
        }
        assertNull(NotificationTargetCodec.decode("bogus", "x"))
        assertNull(NotificationTargetCodec.decode("circle", null))
        assertNull(NotificationTargetCodec.decode("circle", " "))
        assertNull(NotificationTargetCodec.decode(null, null))
    }

    @Test
    fun `each category leads to its own screen`() {
        assertEquals(NotificationTarget.OpenCircle(circle), NotificationTemplates.targetFor(event(EventKind.MemberJoined)))
        assertEquals(NotificationTarget.OpenLocationSharing, NotificationTemplates.targetFor(event(EventKind.LocationShareGranted, EventCategory.Location, EventPriority.Important)))
        assertEquals(NotificationTarget.OpenSession, NotificationTemplates.targetFor(event(EventKind.SessionEnded(SessionEndReason.Expired), EventCategory.Security, EventPriority.Important)))
    }

    // ---- channels ------------------------------------------------------------------

    @Test
    fun `channel follows product meaning, never a producer's wish`() {
        assertEquals(NotificationChannelKind.General, NotificationTemplates.channelFor(event(EventKind.MemberJoined)))
        assertEquals(NotificationChannelKind.Important, NotificationTemplates.channelFor(event(EventKind.RemovedFromCircle, priority = EventPriority.Important)))
        assertEquals(NotificationChannelKind.Security, NotificationTemplates.channelFor(event(EventKind.SessionEnded(SessionEndReason.Revoked), EventCategory.Security, EventPriority.Important)))
        assertEquals(3, NotificationChannelKind.entries.size)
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
            event(EventKind.SessionEnded(SessionEndReason.Revoked), EventCategory.Security, EventPriority.Important)
        )
        val forbidden = listOf("acct_", "secret", "c1-", "tok_", "http", "°", "latitude")
        kinds.forEach { e ->
            val n = NotificationTemplates.render(e, "Family", "circle:c1")
            val texts = listOf(n.title, n.text, n.publicText)
            texts.forEach { t -> forbidden.forEach { f -> assertFalse("'$f' in '$t'", t.contains(f, ignoreCase = true)) } }
            // The lock-screen text never carries the circle's name either.
            assertFalse(n.publicText.contains("Family"))
            assertTrue(n.title.isNotBlank() && n.text.isNotBlank())
        }
    }

    @Test
    fun `a missing circle name degrades to a phrase, not a blank`() {
        val n = NotificationTemplates.render(event(EventKind.MemberJoined), null, null)
        assertEquals("Someone joined a circle", n.title)
        assertEquals("3 updates in a circle", NotificationTemplates.groupSummary(3, null))
    }

    // ---- preferences codec ---------------------------------------------------------

    @Test
    fun `preferences round-trip and anything malformed falls back to the defaults`() {
        val p = NotificationPreferences(
            circleEnabled = false, locationEnabled = true,
            quiet = QuietPeriod(enabled = true, days = setOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY), start = LocalTime.of(21, 30), end = LocalTime.of(6, 45))
        )
        assertEquals(p, NotificationPreferencesCodec.decode(NotificationPreferencesCodec.encode(p)))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode(null))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v0|true|true|false|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v1|maybe|true|false|1|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v1|true|true|true|9|22:00|07:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("v1|true|true|true|1|22:00|22:00"))
        assertEquals(NotificationPreferences.Default, NotificationPreferencesCodec.decode("garbage"))
    }
}
