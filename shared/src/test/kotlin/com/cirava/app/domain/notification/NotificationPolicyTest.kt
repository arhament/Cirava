package com.cirava.app.domain.notification

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.event.SessionEndReason
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetySessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The policy table, refusal first: muted, duplicate, in the app, quiet, over budget —
 * and only then delivered. Every branch names its reason.
 */
class NotificationPolicyTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val zone: ZoneId = ZoneId.of("Asia/Karachi") // UTC+5: 17:00 local at `now`
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val circle = CircleId("c1")

    private fun event(
        kind: EventKind = EventKind.MemberJoined,
        priority: EventPriority = EventPriority.Normal,
        category: EventCategory = EventCategory.Circle,
        actor: AccountId? = sara,
        id: String = "e1"
    ) = CiravaEvent(EventId(id), now, category, priority, me, actor, if (category == EventCategory.Security) null else circle, kind)

    private val security = CiravaEvent(EventId("s1"), now, EventCategory.Security, EventPriority.Important, me, null, null, EventKind.SessionEnded(SessionEndReason.Expired))

    private fun context(
        prefs: NotificationPreferences = NotificationPreferences.Default,
        foreground: Boolean = false,
        ledger: DeliveryLedger = DeliveryLedger(),
        at: Instant = now
    ) = PolicyContext(prefs, at, zone, foreground, ledger)

    // ---- switches -----------------------------------------------------------------

    @Test
    fun `a muted category is suppressed, and security cannot be muted`() {
        val prefs = NotificationPreferences(circleEnabled = false, locationEnabled = false)
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), NotificationPolicy.decide(event(), context(prefs)))
        assertEquals(
            NotificationDecision.Suppress(DecisionReason.CategoryMuted),
            NotificationPolicy.decide(event(EventKind.LocationShareGranted, EventPriority.Important, EventCategory.Location), context(prefs))
        )
        assertTrue(NotificationPolicy.decide(security, context(prefs)) is NotificationDecision.DeliverNow)
    }

    /**
     * An alert to an emergency contact names no circle. The group key was `circleId!!`, so the first one
     * to reach a phone with Cirava in the background would have thrown (found 2026-11-24); in front it
     * returned before the line, which is why nothing had noticed.
     */
    @Test
    fun `an alert and a request to an emergency contact are shown in the background, without a circle`() {
        val alert = CiravaEvent(
            EventId("a1"), now, EventCategory.Safety, EventPriority.Urgent, me, sara, null,
            EventKind.EmergencyContactAlert(SafetyAlertId("alert-1"), com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested)
        )
        assertEquals(NotificationDecision.DeliverNow(null, DecisionReason.Urgent), NotificationPolicy.decide(alert, context()))
        val request = CiravaEvent(
            EventId("r1"), now, EventCategory.Safety, EventPriority.Normal, me, sara, null,
            EventKind.EmergencyContactRequested(com.cirava.app.domain.safety.EmergencyContactId("contact-1"))
        )
        assertEquals(NotificationDecision.DeliverNow(null), NotificationPolicy.decide(request, context()))
    }

    // ---- deduplication ------------------------------------------------------------

    @Test
    fun `the same fact inside the window is a duplicate, outside it is not, and a different kind never is`() {
        val ledger = DeliveryLedger()
        ledger.record(event(id = "first"), "circle:c1", now.minusSeconds(60))
        assertEquals(NotificationDecision.Suppress(DecisionReason.Duplicate), NotificationPolicy.decide(event(id = "second"), context(ledger = ledger)))
        assertTrue(NotificationPolicy.decide(event(id = "later"), context(ledger = ledger, at = now.plusSeconds(11 * 60))) is NotificationDecision.DeliverNow)
        assertTrue(NotificationPolicy.decide(event(kind = EventKind.MemberLeft, priority = EventPriority.Informational, id = "other"), context(ledger = ledger)) is NotificationDecision.InAppOnly)
    }

    @Test
    fun `dedup keys distinguish actor, circle and kind`() {
        val a = event(actor = sara)
        val b = event(actor = AccountId("acct_other"))
        assertTrue(a.dedupKey != b.dedupKey)
        assertTrue(event(kind = EventKind.RoleChanged(com.cirava.app.domain.circle.Role.Member, com.cirava.app.domain.circle.Role.Admin)).dedupKey != a.dedupKey)
    }

    // ---- in-app -------------------------------------------------------------------

    @Test
    fun `informational events never leave the app`() {
        assertEquals(NotificationDecision.InAppOnly(DecisionReason.Informational), NotificationPolicy.decide(event(EventKind.MemberLeft, EventPriority.Informational), context()))
    }

    @Test
    fun `a person looking at the app gets a line, not a notification — and no redundant security notice`() {
        assertEquals(NotificationDecision.InAppOnly(DecisionReason.AppInForeground), NotificationPolicy.decide(event(), context(foreground = true)))
        assertEquals(NotificationDecision.Suppress(DecisionReason.AppInForeground), NotificationPolicy.decide(security, context(foreground = true)))
    }

    // ---- quiet period -------------------------------------------------------------

    @Test
    fun `quiet hours defer routine and important alike in this phase`() {
        val quiet = QuietPeriod(enabled = true, days = DayOfWeek.entries.toSet(), start = LocalTime.of(16, 0), end = LocalTime.of(18, 0))
        val prefs = NotificationPreferences(quiet = quiet)
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), NotificationPolicy.decide(event(), context(prefs)))
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), NotificationPolicy.decide(security, context(prefs)))
        // 18:00 local = 13:00Z: the window has ended.
        assertTrue(NotificationPolicy.decide(event(), context(prefs, at = now.plusSeconds(3600))) is NotificationDecision.DeliverNow)
    }

    @Test
    fun `a quiet period crossing midnight belongs to the day it started`() {
        val quiet = QuietPeriod(enabled = true, days = setOf(DayOfWeek.WEDNESDAY), start = LocalTime.of(22, 0), end = LocalTime.of(7, 0))
        // 2026-09-16 is a Wednesday. 23:00 Wed local (18:00Z) → active.
        assertTrue(quiet.isActive(Instant.parse("2026-09-16T18:00:00Z"), zone))
        // 06:00 Thu local (01:00Z Thu) → still the Wednesday window.
        assertTrue(quiet.isActive(Instant.parse("2026-09-17T01:00:00Z"), zone))
        // 08:00 Thu local → over.
        assertTrue(!quiet.isActive(Instant.parse("2026-09-17T03:00:00Z"), zone))
        // 23:00 Thu local → Thursday is not a quiet day.
        assertTrue(!quiet.isActive(Instant.parse("2026-09-17T18:00:00Z"), zone))
        // Disabled or no days → never.
        assertTrue(!quiet.copy(enabled = false).isActive(Instant.parse("2026-09-16T18:00:00Z"), zone))
        assertTrue(!quiet.copy(days = emptySet()).isActive(Instant.parse("2026-09-16T18:00:00Z"), zone))
    }

    @Test
    fun `quiet hours are read in the given zone, not UTC`() {
        val quiet = QuietPeriod(enabled = true, days = DayOfWeek.entries.toSet(), start = LocalTime.of(16, 0), end = LocalTime.of(18, 0))
        assertTrue(quiet.isActive(now, zone))            // 17:00 Karachi
        assertTrue(!quiet.isActive(now, ZoneId.of("UTC"))) // 12:00 UTC
    }

    @Test
    fun `a zero-length quiet period is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { QuietPeriod(true, setOf(DayOfWeek.MONDAY), LocalTime.NOON, LocalTime.NOON) }
    }

    // ---- budget and grouping ------------------------------------------------------

    @Test
    fun `over budget folds into the group instead of dropping, and important events bypass`() {
        val ledger = DeliveryLedger()
        repeat(5) { i -> ledger.record(event(id = "e$i", actor = AccountId("acct_$i")), "circle:c1", now.minusSeconds(60L * i)) }
        assertEquals(NotificationDecision.Group("circle:c1", DecisionReason.OverBudget), NotificationPolicy.decide(event(id = "sixth", actor = AccountId("acct_new")), context(ledger = ledger)))
        assertEquals(
            NotificationDecision.DeliverNow("circle:c1"),
            NotificationPolicy.decide(event(EventKind.RemovedFromCircle, EventPriority.Important, id = "imp"), context(ledger = ledger))
        )
        // The window rolls: an hour later the budget is fresh.
        assertTrue(NotificationPolicy.decide(event(id = "much-later", actor = AccountId("acct_z")), context(ledger = ledger, at = now.plus(2.hours.inWholeSeconds, java.time.temporal.ChronoUnit.SECONDS))) is NotificationDecision.DeliverNow)
    }

    @Test
    fun `circle and location events group per circle, security never groups`() {
        assertEquals("circle:c1", NotificationPolicy.groupKey(event()))
        assertEquals("circle:c1", NotificationPolicy.groupKey(event(EventKind.LocationShareGranted, EventPriority.Important, EventCategory.Location)))
        assertEquals(null, NotificationPolicy.groupKey(security))
        assertEquals(NotificationDecision.DeliverNow(null), NotificationPolicy.decide(security, context()))
    }

    @Test
    fun `the ledger forgets beyond its retention and the budget policy rejects nonsense`() {
        val ledger = DeliveryLedger(retain = 30.minutes)
        ledger.record(event(id = "old"), "circle:c1", now.minusSeconds(3600))
        ledger.record(event(id = "new", actor = AccountId("acct_n")), "circle:c1", now)
        assertEquals(1, ledger.countInGroupSince("circle:c1", now.minusSeconds(7200)))
        assertThrows(IllegalArgumentException::class.java) { NotificationBudgetPolicy(perGroupPerWindow = 0) }
    }

    // ---- determinism ----------------------------------------------------------------

    @Test
    fun `same event, same context, same decision`() {
        val ctx = context()
        assertEquals(NotificationPolicy.decide(event(), ctx), NotificationPolicy.decide(event(), ctx))
    }

    // ---- event invariants -----------------------------------------------------------

    @Test
    fun `an event is never addressed to its own actor and security events carry no circle`() {
        assertThrows(IllegalArgumentException::class.java) { event(actor = me) }
        assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("x"), now, EventCategory.Circle, EventPriority.Normal, me, sara, null, EventKind.MemberJoined)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CiravaEvent(EventId("x"), now, EventCategory.Security, EventPriority.Normal, me, null, null, EventKind.MemberJoined)
        }
    }

    // ---- safety and Urgent (docs/adr/0022) -------------------------------------------

    private val urgent = event(EventKind.HelpRequested(SafetyAlertId("a1")), EventPriority.Urgent, EventCategory.Safety, id = "u1")
    private val routineSafety = event(EventKind.SafetySessionStarted(SafetySessionId("s1")), EventPriority.Normal, EventCategory.Safety, id = "r1")

    @Test
    fun `the safety switch mutes routine safety activity and never an urgent alert`() {
        val prefs = NotificationPreferences(safetyEnabled = false, circleEnabled = false, locationEnabled = false)
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), NotificationPolicy.decide(routineSafety, context(prefs)))
        assertEquals(NotificationDecision.DeliverNow("safety:c1", DecisionReason.Urgent), NotificationPolicy.decide(urgent, context(prefs)))
        // The subject's own Important line about their missed deadline is routine for the switch's purposes.
        val mine = event(EventKind.CheckInMissed(SafetyAlertId("a1")), EventPriority.Important, EventCategory.Safety, actor = null, id = "m1")
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), NotificationPolicy.decide(mine, context(prefs)))
        assertEquals(NotificationDecision.DeliverNow("safety:c1"), NotificationPolicy.decide(mine, context()))
    }

    @Test
    fun `urgent crosses quiet hours and the budget, but is still deduplicated and still a line in the foreground`() {
        val quiet = QuietPeriod(enabled = true, days = DayOfWeek.entries.toSet(), start = LocalTime.of(16, 0), end = LocalTime.of(18, 0))
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), NotificationPolicy.decide(routineSafety, context(NotificationPreferences(quiet = quiet))))
        assertEquals(NotificationDecision.DeliverNow("safety:c1", DecisionReason.Urgent), NotificationPolicy.decide(urgent, context(NotificationPreferences(quiet = quiet))))

        val ledger = DeliveryLedger()
        repeat(5) { i -> ledger.record(event(id = "e$i", actor = AccountId("acct_$i"), category = EventCategory.Safety, kind = EventKind.SafetySessionStarted(SafetySessionId("s$i"))), "safety:c1", now.minusSeconds(60L * i)) }
        assertEquals(NotificationDecision.Group("safety:c1", DecisionReason.OverBudget), NotificationPolicy.decide(event(EventKind.SafetySessionStarted(SafetySessionId("s9")), EventPriority.Normal, EventCategory.Safety, actor = AccountId("acct_new"), id = "n"), context(ledger = ledger)))
        assertEquals(NotificationDecision.DeliverNow("safety:c1", DecisionReason.Urgent), NotificationPolicy.decide(urgent, context(ledger = ledger)))

        ledger.record(urgent, "safety:c1", now.minusSeconds(30))
        assertEquals(NotificationDecision.Suppress(DecisionReason.Duplicate), NotificationPolicy.decide(urgent.copy(id = EventId("u2")), context(ledger = ledger)))
        // A different alert is a different fact.
        assertTrue(NotificationPolicy.decide(event(EventKind.HelpRequested(SafetyAlertId("a2")), EventPriority.Urgent, EventCategory.Safety, id = "u3"), context(ledger = ledger)) is NotificationDecision.DeliverNow)

        assertEquals(NotificationDecision.InAppOnly(DecisionReason.AppInForeground), NotificationPolicy.decide(urgent, context(foreground = true)))
    }

    @Test
    fun `safety groups apart from circle chatter`() {
        assertEquals("safety:c1", NotificationPolicy.groupKey(urgent))
        assertEquals("safety:c1", NotificationPolicy.groupKey(routineSafety))
        assertTrue(NotificationPolicy.groupKey(event()) != NotificationPolicy.groupKey(routineSafety))
    }
}
