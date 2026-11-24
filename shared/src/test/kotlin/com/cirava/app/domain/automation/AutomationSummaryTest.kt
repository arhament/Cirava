package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.util.Locale

/**
 * The sentence a rule reads as (docs/adr/0046). One generator for the builder's preview and the
 * server's notification, because two would drift and the drift would land on the person who had read
 * one and then received the other.
 */
class AutomationSummaryTest {

    private val me = AccountId("acct_me")
    private val mum = AccountId("acct_mum")
    private val arham = AccountId("acct_arham")
    private val circle = CircleId("c_family")
    private val now: Instant = Instant.parse("2026-10-02T12:00:00Z")
    private val uk = Locale.UK

    private val names = AutomationSummary.Names(
        members = mapOf("acct_mum" to "Mum", "acct_arham" to "Arham", "acct_me" to "Me"),
        places = mapOf("p_home" to "Home", "p_school" to "School"),
        circle = "Family"
    )

    private fun rule(
        trigger: AutomationTrigger,
        conditions: List<AutomationCondition> = emptyList(),
        action: AutomationAction = AutomationAction.RemindMe,
        scope: AutomationScope = AutomationScope.Personal,
        subject: AccountId = me
    ) = Automation(
        id = AutomationId("auto_1"), owner = me, subject = subject, scope = scope,
        trigger = trigger, conditions = conditions, action = action, createdAt = now, updatedAt = now
    )

    private fun summary(r: Automation) = AutomationSummary.of(r, names, uk)

    @Test
    fun `a time is written the way the reader's clock writes it, where that is known`() {
        val r = rule(
            AutomationTrigger.AtTime(LocalTime.of(15, 40), DayOfWeek.entries.toSet(), "Asia/Karachi"),
            listOf(AutomationCondition.TimeWindow(LocalTime.of(18, 5), LocalTime.MIDNIGHT, "Asia/Karachi"))
        )
        val twelve = names.copy(clock = { java.time.format.DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(it) })
        assertTrue(AutomationSummary.of(r, twelve, uk).contains("3:40 PM") && AutomationSummary.of(r, twelve, uk).contains("6:05 PM"))
        assertTrue(summary(r).contains("15:40"))
    }

    // ---- the brief's own examples ----------------------------------------------------------------

    @Test
    fun `when Mum arrives Home after 6 PM, notify Arham`() {
        val r = rule(
            trigger = AutomationTrigger.EntersPlace("p_home"),
            conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(18, 0), LocalTime.MIDNIGHT, "Asia/Karachi")),
            action = AutomationAction.Notify(arham),
            scope = AutomationScope.Circle(circle),
            subject = mum
        )
        assertEquals("When Mum arrives at Home after 18:00, notify Arham.", summary(r))
    }

    @Test
    fun `when I start driving, notify my circle`() {
        val r = rule(
            trigger = AutomationTrigger.StartsDriving,
            action = AutomationAction.NotifyCircle,
            scope = AutomationScope.Circle(circle)
        )
        // "I", not "Me": a rule about yourself read by yourself should not be oddly distant.
        assertEquals("When I start driving, notify Family.", summary(r))
    }

    @Test
    fun `when a plan starts in 30 minutes, remind me`() {
        val r = rule(trigger = AutomationTrigger.GatheringSoon(Duration.ofMinutes(30)))
        assertEquals("When a plan starts in 30 minutes, remind me.", summary(r))
    }

    @Test
    fun `when my trip is 10 minutes from arriving, notify the person I chose`() {
        val r = rule(
            trigger = AutomationTrigger.TripWithin(Duration.ofMinutes(10)),
            action = AutomationAction.Notify(mum),
            scope = AutomationScope.Circle(circle)
        )
        assertEquals("When my trip is 10 minutes from arriving, notify Mum.", summary(r))
    }

    // ---- grammar that has to work for both people --------------------------------------------------

    @Test
    fun `the verb agrees with who the rule is about`() {
        val mine = rule(trigger = AutomationTrigger.StopsDriving)
        assertEquals("When I stop driving, remind me.", summary(mine))

        val hers = rule(
            trigger = AutomationTrigger.StopsDriving,
            action = AutomationAction.Notify(arham),
            scope = AutomationScope.Circle(circle),
            subject = mum
        )
        assertEquals("When Mum stops driving, notify Arham.", summary(hers))
    }

    @Test
    fun `a possessive reads naturally for both`() {
        assertTrue(summary(rule(trigger = AutomationTrigger.TripCompletes)).startsWith("When my trip finishes"))
        val hers = rule(
            trigger = AutomationTrigger.TripCompletes,
            action = AutomationAction.Notify(arham),
            scope = AutomationScope.Circle(circle),
            subject = mum
        )
        assertTrue(summary(hers), summary(hers).startsWith("When Mum's trip finishes"))
    }

    // ---- days and durations ------------------------------------------------------------------------

    @Test
    fun `named day sets are named, not listed`() {
        fun at(days: Set<DayOfWeek>) = summary(rule(trigger = AutomationTrigger.AtTime(LocalTime.of(8, 0), days, "UTC")))
        // "Monday, Tuesday, Wednesday, Thursday and Friday" is a sentence nobody reads.
        assertTrue(at(setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)).contains("on weekdays"))
        assertTrue(at(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)).contains("on weekends"))
        assertTrue(at(DayOfWeek.entries.toSet()).contains("on every day"))
        assertTrue(at(setOf(DayOfWeek.MONDAY)).contains("on Monday"))
        assertTrue(at(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY)).contains("on Monday and Wednesday"))
    }

    @Test
    fun `a duration reads as a duration, and is never hedged`() {
        fun eta(d: Duration) = summary(rule(trigger = AutomationTrigger.TripWithin(d)))
        assertTrue(eta(Duration.ofMinutes(1)).contains("1 minute from"))
        assertTrue(eta(Duration.ofMinutes(45)).contains("45 minutes from"))
        assertTrue(eta(Duration.ofHours(1)).contains("1 hour from"))
        assertTrue(eta(Duration.ofMinutes(90)).contains("1 hour 30 minutes from"))
        // A threshold the author typed is exact: "about 10 minutes" would be Cirava hedging their words.
        assertFalse(eta(Duration.ofMinutes(10)).contains("about"))
    }

    // ---- what it must never show -------------------------------------------------------------------

    @Test
    fun `no summary shows an identifier, JSON, SQL or an internal fact name`() {
        val everyTrigger = listOf(
            AutomationTrigger.EntersPlace("p_home"),
            AutomationTrigger.LeavesPlace("p_school"),
            AutomationTrigger.StartsDriving,
            AutomationTrigger.StopsDriving,
            AutomationTrigger.BecomesActivity(ActivityKind.Walking),
            AutomationTrigger.BecomesActivity(ActivityKind.Cycling),
            AutomationTrigger.BecomesActivity(ActivityKind.Stationary),
            AutomationTrigger.TripStarts,
            AutomationTrigger.TripWithin(Duration.ofMinutes(10)),
            AutomationTrigger.TripArrives,
            AutomationTrigger.TripCompletes,
            AutomationTrigger.GatheringSoon(Duration.ofMinutes(30)),
            AutomationTrigger.GatheringCancelled,
            AutomationTrigger.GatheringBegins,
            AutomationTrigger.AtTime(LocalTime.of(8, 0), setOf(DayOfWeek.MONDAY), "UTC")
        )
        everyTrigger.forEach { trigger ->
            val text = summary(rule(trigger = trigger))
            listOf("acct_", "p_home", "p_school", "auto_", "c_family", "{", "}", "SELECT", "FactKind", "DrivingStarted", "null").forEach { forbidden ->
                assertFalse("'$trigger' leaked '$forbidden': $text", text.contains(forbidden))
            }
            // And it is a sentence, not a fragment.
            assertTrue(text, text.startsWith("When ") && text.endsWith("."))
        }
    }

    @Test
    fun `a missing name becomes a neutral noun, never an identifier`() {
        // A gap in the caller's data. "notify acct_7f3a…" would be worse than admitting it.
        val bare = AutomationSummary.of(
            rule(
                trigger = AutomationTrigger.EntersPlace("p_unknown"),
                action = AutomationAction.Notify(AccountId("acct_stranger")),
                scope = AutomationScope.Circle(circle),
                subject = AccountId("acct_stranger2")
            ),
            AutomationSummary.Names(),
            uk
        )
        assertEquals("When someone arrives at a place, notify someone.", bare)
        assertFalse(bare, bare.contains("acct_"))
    }

    @Test
    fun `the author's own words are shown back to them, quoted`() {
        val r = rule(
            trigger = AutomationTrigger.StartsDriving,
            action = AutomationAction.SendMessage("On my way"),
            scope = AutomationScope.Circle(circle)
        )
        val text = summary(r)
        // Quoted so it is clear which part is theirs and which part is Cirava's.
        assertTrue(text, text.contains("send “On my way”"))
    }

    @Test
    fun `the parts and the sentence are generated from the same place`() {
        val r = rule(
            trigger = AutomationTrigger.EntersPlace("p_home"),
            conditions = listOf(AutomationCondition.OnDays(setOf(DayOfWeek.MONDAY))),
            action = AutomationAction.Notify(mum),
            scope = AutomationScope.Circle(circle),
            subject = mum
        )
        val (trigger, conditions, action) = AutomationSummary.parts(r, names, uk)
        val sentence = summary(r)
        // A builder laying the rule out in rows and the sentence it previews cannot disagree.
        assertTrue(sentence, sentence.contains(trigger))
        conditions.forEach { assertTrue(sentence, sentence.contains(it)) }
        assertTrue(sentence, sentence.contains(action))
    }

    @Test
    fun `every condition has a phrase, so none is silently dropped from the sentence`() {
        val all = listOf(
            AutomationCondition.TimeWindow(LocalTime.of(9, 0), LocalTime.of(17, 0), "UTC"),
            AutomationCondition.OnDays(setOf(DayOfWeek.FRIDAY)),
            AutomationCondition.AboutMember(mum),
            AutomationCondition.AtPlace("p_school"),
            AutomationCondition.IsActivity(ActivityKind.Driving)
        )
        all.forEach { c ->
            val (_, phrases, _) = AutomationSummary.parts(rule(trigger = AutomationTrigger.StartsDriving, conditions = listOf(c)), names, uk)
            assertEquals("$c produced no phrase", 1, phrases.size)
            assertTrue(phrases.single().isNotBlank())
        }
        // The device-only conditions too, which a server-side rule will never carry but a personal
        // one will.
        listOf(AutomationCondition.OnATrip, AutomationCondition.InvitedToGathering, AutomationCondition.BatteryBelow(20), AutomationCondition.Charging).forEach { c ->
            val (_, phrases, _) = AutomationSummary.parts(rule(trigger = AutomationTrigger.StartsDriving, conditions = listOf(c)), names, uk)
            assertEquals("$c produced no phrase", 1, phrases.size)
        }
    }

    @Test
    fun `every action has a phrase`() {
        val circleScope = AutomationScope.Circle(circle)
        listOf(
            AutomationAction.RemindMe to AutomationScope.Personal,
            AutomationAction.Notify(mum) to AutomationScope.Personal,
            AutomationAction.NotifyCircle to circleScope,
            AutomationAction.CreateTask("Buy milk") to circleScope,
            AutomationAction.Announce("Dinner at eight") to circleScope,
            AutomationAction.SendMessage("On my way") to circleScope
        ).forEach { (action, scope) ->
            val (_, _, phrase) = AutomationSummary.parts(rule(trigger = AutomationTrigger.StartsDriving, action = action, scope = scope), names, uk)
            assertTrue("$action produced no phrase", phrase.isNotBlank())
            assertFalse("$action leaked a class name: $phrase", phrase.contains("Action"))
        }
    }

    // ---- a check-in action (docs/adr/0048) --------------------------------------------------------

    @Test
    fun `when I leave work, check on me until I reach Home`() {
        val r = rule(
            trigger = AutomationTrigger.LeavesPlace("p_school"),
            action = AutomationAction.StartCheckIn(java.time.Duration.ofMinutes(90), arriveAtPlaceId = "p_home"),
            scope = AutomationScope.Circle(circle)
        )
        assertEquals("When I leave School, check on me for 1 hour 30 minutes or until I reach Home.", summary(r))
        val back = AutomationWire.decodeAction(AutomationWire.encode(r.action))
        assertEquals("a check-in survives the wire exactly", r.action, back)
    }

    @Test
    fun `a check-in rule is a circle rule about its own author, within the check-in bounds`() {
        val checkIn = AutomationAction.StartCheckIn(java.time.Duration.ofHours(1))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { rule(AutomationTrigger.StartsDriving, action = checkIn) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            rule(AutomationTrigger.StartsDriving, action = checkIn, scope = AutomationScope.Circle(circle), subject = mum)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AutomationAction.StartCheckIn(java.time.Duration.ofMinutes(1)) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AutomationAction.StartCheckIn(java.time.Duration.ofHours(25)) }
        org.junit.Assert.assertEquals(com.cirava.app.domain.permission.Action.StartSafetySession, AutomationEngine.permissionFor(checkIn))
    }
}
