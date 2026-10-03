package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/**
 * The automation pipeline (docs/adr/0046): trigger match, conditions, the permission the action needs,
 * idempotency, cooldown and loop depth — in that order, and the order is the point.
 */
class AutomationEngineTest {

    private val me = AccountId("acct_me")
    private val mum = AccountId("acct_mum")
    private val circle = CircleId("c_family")
    private val now: Instant = Instant.parse("2026-10-02T19:30:00Z")

    private fun rule(
        trigger: AutomationTrigger = AutomationTrigger.StartsDriving,
        conditions: List<AutomationCondition> = emptyList(),
        action: AutomationAction = AutomationAction.RemindMe,
        scope: AutomationScope = AutomationScope.Personal,
        subject: AccountId = me,
        enabled: Boolean = true,
        cooldown: Duration = Duration.ZERO,
        version: Int = 1
    ) = Automation(
        id = AutomationId("auto_1"), owner = me, subject = subject, scope = scope,
        trigger = trigger, conditions = conditions, action = action, enabled = enabled,
        version = version, cooldown = cooldown, createdAt = now, updatedAt = now
    )

    private fun fact(
        kind: FactKind = FactKind.DrivingStarted,
        subject: AccountId = me,
        circleId: CircleId? = null,
        at: Instant = now,
        reference: String? = null,
        depth: Int = 0
    ) = ActivityFact("f1", kind, subject, circleId, at, chainId = "f1", depth = depth, referenceId = reference)

    private fun decide(
        rule: Automation = rule(),
        fact: ActivityFact = fact(),
        observations: AutomationEngine.Observations = AutomationEngine.Observations()
    ) = AutomationEngine.decide(rule, fact, observations, now)

    // ---- the rule shape --------------------------------------------------------------------------

    @Test
    fun `a rule that could never run cannot be built`() {
        // A personal rule has no circle, so an action that needs one is a rule its author wrote by
        // accident. Caught at construction rather than at execution, because being told months later
        // that a rule never fired is worse than being told immediately.
        listOf<() -> Automation>(
            { rule(action = AutomationAction.NotifyCircle) },
            { rule(action = AutomationAction.Announce("hello")) },
            { rule(action = AutomationAction.CreateTask("milk")) },
            { rule(action = AutomationAction.SendMessage("hi")) },
            { rule(subject = mum) }
        ).forEach { build ->
            try {
                build()
                throw AssertionError("a personal rule accepted something only a circle rule can do")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `there is no trigger for becoming Unknown`() {
        // The absence of evidence is not an event. A rule on it would fire on a tunnel, a flat
        // battery and a closed app, and its author would read that as something having happened.
        try {
            AutomationTrigger.BecomesActivity(ActivityKind.Unknown)
            throw AssertionError("a trigger on Unknown was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `a rule holds at most five conditions, and not the same one twice`() {
        val five = listOf(
            AutomationCondition.OnATrip,
            AutomationCondition.Charging,
            AutomationCondition.InvitedToGathering,
            AutomationCondition.BatteryBelow(20),
            AutomationCondition.IsActivity(ActivityKind.Driving)
        )
        rule(conditions = five)
        try {
            rule(conditions = five + AutomationCondition.AtPlace("p1"))
            throw AssertionError("a sixth condition was accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            rule(conditions = listOf(AutomationCondition.OnATrip, AutomationCondition.OnATrip))
            throw AssertionError("a repeated condition was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `an edit makes a new version and enabling does not`() {
        val original = rule()
        val edited = original.edited(action = AutomationAction.RemindMe, at = now.plusSeconds(60))
        assertEquals(2, edited.version)
        // Disabling must not invalidate executions already recorded against this version, so it is
        // not an edit.
        assertEquals(1, original.setEnabled(false, now).version)
    }

    // ---- the order of the pipeline ---------------------------------------------------------------

    @Test
    fun `a disabled rule does nothing, whatever arrives`() {
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.Disabled), decide(rule(enabled = false)))
    }

    @Test
    fun `depth is checked before anything else, so a runaway chain stops even when everything else is valid`() {
        val deep = fact(depth = ActivityFact.MAX_DEPTH)
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.TooDeep), decide(fact = deep))
    }

    @Test
    fun `a fact the trigger does not listen to is skipped by kind`() {
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.WrongFact),
            decide(fact = fact(kind = FactKind.WalkingStarted))
        )
    }

    @Test
    fun `a fact about somebody else is skipped, even in the same circle`() {
        val circleRule = rule(scope = AutomationScope.Circle(circle), subject = mum, action = AutomationAction.NotifyCircle)
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.WrongSubject),
            decide(circleRule, fact(subject = me, circleId = circle))
        )
    }

    @Test
    fun `a fact from a different circle is skipped`() {
        val circleRule = rule(scope = AutomationScope.Circle(circle), action = AutomationAction.NotifyCircle)
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.WrongCircle),
            decide(circleRule, fact(circleId = CircleId("c_other")))
        )
    }

    @Test
    fun `the right kind of fact about the wrong place does not match`() {
        val atHome = rule(trigger = AutomationTrigger.EntersPlace("p_home"))
        // PlaceEntered for the office arrives as the right kind. Kind alone is not a match.
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.TriggerMismatch),
            decide(atHome, fact(kind = FactKind.PlaceEntered, reference = "p_office"))
        )
        assertTrue(decide(atHome, fact(kind = FactKind.PlaceEntered, reference = "p_home")) is AutomationEngine.Decision.Run)
    }

    @Test
    fun `stopping driving is one trigger, not three`() {
        // The whole reason DrivingEnded exists: "tell me when Dad stops driving" must not require
        // enumerating walking, cycling and stationary.
        val stops = rule(trigger = AutomationTrigger.StopsDriving)
        assertTrue(decide(stops, fact(kind = FactKind.DrivingEnded)) is AutomationEngine.Decision.Run)
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.WrongFact),
            decide(stops, fact(kind = FactKind.WalkingStarted))
        )
    }

    // ---- conditions ------------------------------------------------------------------------------

    @Test
    fun `a condition that cannot be observed fails closed`() {
        // A rule that fires when its own test could not be evaluated does something its author did
        // not ask for. Every unobservable condition denies rather than defaulting to true.
        val battery = rule(conditions = listOf(AutomationCondition.BatteryBelow(20)))
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed), decide(battery))
        assertTrue(decide(battery, observations = AutomationEngine.Observations(batteryPercent = 15)) is AutomationEngine.Decision.Run)
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed),
            decide(battery, observations = AutomationEngine.Observations(batteryPercent = 50))
        )

        val charging = rule(conditions = listOf(AutomationCondition.Charging))
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed), decide(charging))
        assertTrue(decide(charging, observations = AutomationEngine.Observations(charging = true)) is AutomationEngine.Decision.Run)

        val invited = rule(conditions = listOf(AutomationCondition.InvitedToGathering))
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed), decide(invited))
    }

    @Test
    fun `a time window is read in the zone the rule was written in`() {
        // 19:30 UTC is 00:30 in Karachi: a rule written as "after 18:00" in Lahore must not fire an
        // hour early because the server runs in UTC — the mistake ADR 0044 avoided for gatherings.
        val after6Karachi = rule(conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(18, 0), LocalTime.MIDNIGHT, "Asia/Karachi")))
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed), decide(after6Karachi))

        val after6Utc = rule(conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(18, 0), LocalTime.MIDNIGHT, "UTC")))
        assertTrue(decide(after6Utc) is AutomationEngine.Decision.Run)
    }

    @Test
    fun `a window that spans midnight is two ranges, not none`() {
        val overnight = AutomationCondition.TimeWindow(LocalTime.of(22, 0), LocalTime.of(6, 0), "UTC")
        assertTrue(overnight.holds(LocalTime.of(23, 30)))
        assertTrue(overnight.holds(LocalTime.of(2, 0)))
        assertFalse(overnight.holds(LocalTime.of(12, 0)))
        // And the boundaries: inclusive at the start, exclusive at the end, so two adjoining windows
        // cannot both match the same instant.
        assertTrue(overnight.holds(LocalTime.of(22, 0)))
        assertFalse(overnight.holds(LocalTime.of(6, 0)))
    }

    @Test
    fun `an unparseable zone fails closed rather than falling back to the server's`() {
        val nonsense = rule(conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(0, 0), LocalTime.of(23, 59), "Mars/Olympus")))
        assertEquals(AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed), decide(nonsense))
    }

    @Test
    fun `a day condition is read in the rule's own zone`() {
        // 2026-10-02T19:30Z is a Friday in UTC and already Saturday in Karachi.
        val friday = rule(
            trigger = AutomationTrigger.AtTime(LocalTime.of(19, 30), setOf(DayOfWeek.FRIDAY), "UTC"),
            conditions = listOf(AutomationCondition.OnDays(setOf(DayOfWeek.FRIDAY)))
        )
        assertTrue(decide(friday, fact(kind = FactKind.TimeReached)) is AutomationEngine.Decision.Run)

        val fridayKarachi = rule(
            trigger = AutomationTrigger.AtTime(LocalTime.of(19, 30), setOf(DayOfWeek.FRIDAY), "Asia/Karachi"),
            conditions = listOf(AutomationCondition.OnDays(setOf(DayOfWeek.FRIDAY)))
        )
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed),
            decide(fridayKarachi, fact(kind = FactKind.TimeReached))
        )
    }

    @Test
    fun `every condition must hold, not merely one`() {
        val both = rule(conditions = listOf(AutomationCondition.OnATrip, AutomationCondition.Charging))
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.ConditionFailed),
            decide(both, observations = AutomationEngine.Observations(onATrip = true))
        )
        assertTrue(decide(both, observations = AutomationEngine.Observations(onATrip = true, charging = true)) is AutomationEngine.Decision.Run)
    }

    // ---- authorization ---------------------------------------------------------------------------

    @Test
    fun `the engine hands back the permission the action needs, not one about automation`() {
        // Decision 10 in one assertion. If this returned ExecuteAutomation, a rule would be a
        // standing grant — which is the single thing this subsystem must never become.
        fun requires(action: AutomationAction) = AutomationEngine.permissionFor(action)
        assertEquals(Action.SendMessage, requires(AutomationAction.SendMessage("hi")))
        assertEquals(Action.CreateAnnouncement, requires(AutomationAction.Announce("hi")))
        assertEquals(Action.ManageTask, requires(AutomationAction.CreateTask("milk")))
        assertEquals(Action.ViewCircle, requires(AutomationAction.Notify(mum)))
        assertEquals(Action.ViewCircle, requires(AutomationAction.NotifyCircle))
        // A reminder to oneself involves no third party, so there is nothing to ask. Null is "nobody
        // else is involved", never "allowed".
        assertNull(requires(AutomationAction.RemindMe))

        // And no automation action maps to something that sounds like permission to automate.
        assertFalse(Action.entries.map { it.name }.contains("ExecuteAutomation"))
    }

    @Test
    fun `a Run decision cannot be reached without being handed the question to ask`() {
        val messaging = rule(
            scope = AutomationScope.Circle(circle),
            action = AutomationAction.SendMessage("on my way")
        )
        val run = decide(messaging, fact(circleId = circle)) as AutomationEngine.Decision.Run
        // There is no path from a fact to an action that does not carry the permission with it.
        assertEquals(Action.SendMessage, run.requires)
    }

    // ---- idempotency and cooldown ----------------------------------------------------------------

    @Test
    fun `an execution already recorded is not repeated`() {
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.AlreadyExecuted),
            decide(observations = AutomationEngine.Observations(alreadyExecuted = true))
        )
    }

    @Test
    fun `the execution key is rule, version and fact — so an edit does not re-run a fact already acted on`() {
        val r = rule()
        val f = fact()
        assertEquals("auto_1:1:f1", AutomationEngine.executionKey(r, f))
        // A different version is a different key, so an edited rule starts fresh...
        assertEquals("auto_1:2:f1", AutomationEngine.executionKey(r.edited(at = now), f))
        // ...and the same version with the same fact is the same key, however many times it arrives.
        assertEquals(AutomationEngine.executionKey(r, f), AutomationEngine.executionKey(r, f.copy(at = now.plusSeconds(99))))
    }

    @Test
    fun `a cooldown suppresses a second firing, and expires`() {
        val cooled = rule(cooldown = Duration.ofMinutes(10))
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.CoolingDown),
            decide(cooled, observations = AutomationEngine.Observations(lastRunAt = now.minusSeconds(60)))
        )
        assertTrue(
            decide(cooled, observations = AutomationEngine.Observations(lastRunAt = now.minusSeconds(601))) is AutomationEngine.Decision.Run
        )
        // Never run before is not cooling down.
        assertTrue(decide(cooled) is AutomationEngine.Decision.Run)
    }

    @Test
    fun `idempotency is checked before the cooldown, so a retry is not reported as a cooldown`() {
        // Both would suppress the action, but they mean different things to whoever reads the
        // execution history: "we already did this" and "we are deliberately not doing it again".
        val cooled = rule(cooldown = Duration.ofMinutes(10))
        assertEquals(
            AutomationEngine.Decision.Skipped(AutomationEngine.Skip.AlreadyExecuted),
            decide(cooled, observations = AutomationEngine.Observations(lastRunAt = now.minusSeconds(60), alreadyExecuted = true))
        )
    }

    @Test
    fun `the default cooldown is not zero, because the common mistake is a rule that fires too often`() {
        // A place whose boundary the GPS straddles, or a drive that pauses at a junction. The cost of
        // that mistake is a notification storm aimed at somebody else.
        assertFalse(Automation.DEFAULT_COOLDOWN.isZero)
    }

    // ---- loops -----------------------------------------------------------------------------------

    @Test
    fun `a chain of actions terminates`() {
        // Automation A announces; a rule on announcements fires B; B changes state that would fire A.
        // Each step deepens the chain, and depth 3 stops it — before the action, not after.
        var f = fact()
        var ran = 0
        repeat(10) {
            val d = decide(fact = f)
            if (d is AutomationEngine.Decision.Run) {
                ran++
                f = f.caused("f-$ran", FactKind.DrivingStarted, now)
            } else {
                assertEquals(AutomationEngine.Skip.TooDeep, (d as AutomationEngine.Decision.Skipped).reason)
                return@repeat
            }
        }
        assertEquals(ActivityFact.MAX_DEPTH, ran)
        assertTrue(f.isTooDeep)
    }

    @Test
    fun `a chain keeps one identity throughout, so it can be followed afterwards`() {
        val first = fact()
        val second = first.caused("f2", FactKind.TimeReached, now)
        val third = second.caused("f3", FactKind.TimeReached, now)
        assertEquals(first.chainId, third.chainId)
        assertEquals(listOf(0, 1, 2), listOf(first.depth, second.depth, third.depth))
    }

    // ---- privacy ---------------------------------------------------------------------------------

    @Test
    fun `a printed rule is identifiers and shapes, never what it says`() {
        val r = rule(
            trigger = AutomationTrigger.EntersPlace("p_home"),
            conditions = listOf(AutomationCondition.TimeWindow(LocalTime.of(18, 0), LocalTime.MIDNIGHT, "Asia/Karachi")),
            action = AutomationAction.RemindMe
        )
        val text = r.toString()
        // A rule is a sentence about a family's habits, and a log line is where nobody is watching
        // what accumulates (docs/adr/0046).
        assertFalse(text, text.contains("p_home"))
        assertFalse(text, text.contains("18:00"))
        assertFalse(text, text.contains("Karachi"))
        assertTrue(text, text.contains("v=1"))
        assertTrue(text, text.contains("EntersPlace"))
    }

    @Test
    fun `an action's own words never reach a printed rule either`() {
        val r = rule(
            scope = AutomationScope.Circle(circle),
            action = AutomationAction.SendMessage("I am on my way, put the kettle on")
        )
        assertFalse(r.toString(), r.toString().contains("kettle"))
    }

    // ---- the lead and the ETA --------------------------------------------------------------------

    @Test
    fun `a gathering reminder fires inside its own lead and not outside it`() {
        // The bug this replaces: the lead was never compared, so a rule asking for half an hour's
        // notice fired on the fact emitted for a rule asking for two hours. It went unnoticed for two
        // checkpoints because nothing in the product emitted the fact at all.
        val r = rule(trigger = AutomationTrigger.GatheringSoon(Duration.ofMinutes(30)))
        val f = fact(kind = FactKind.GatheringStartingSoon, reference = "g1")

        val inside = decide(r, f, AutomationEngine.Observations(untilSubject = Duration.ofMinutes(20)))
        assertTrue("$inside", inside is AutomationEngine.Decision.Run)

        val outside = decide(r, f, AutomationEngine.Observations(untilSubject = Duration.ofHours(2)))
        assertEquals(AutomationEngine.Skip.TriggerMismatch, (outside as AutomationEngine.Decision.Skipped).reason)
    }

    @Test
    fun `the lead boundary is inclusive, because exactly thirty minutes is what was asked for`() {
        val r = rule(trigger = AutomationTrigger.GatheringSoon(Duration.ofMinutes(30)))
        val f = fact(kind = FactKind.GatheringStartingSoon, reference = "g1")
        val at = decide(r, f, AutomationEngine.Observations(untilSubject = Duration.ofMinutes(30)))
        assertTrue("$at", at is AutomationEngine.Decision.Run)
    }

    @Test
    fun `a lead that could not be measured does not fire`() {
        // Fails closed, the same way an unobservable condition does: a rule that fires when its own
        // threshold could not be evaluated is a rule doing something nobody asked for.
        val r = rule(trigger = AutomationTrigger.GatheringSoon(Duration.ofMinutes(30)))
        val f = fact(kind = FactKind.GatheringStartingSoon, reference = "g1")
        val unmeasured = decide(r, f, AutomationEngine.Observations(untilSubject = null))
        assertEquals(AutomationEngine.Skip.TriggerMismatch, (unmeasured as AutomationEngine.Decision.Skipped).reason)
    }

    @Test
    fun `a trip threshold is compared the same way, and a longer one does not fire early`() {
        val tenMinutes = rule(trigger = AutomationTrigger.TripWithin(Duration.ofMinutes(10)))
        val f = fact(kind = FactKind.TripApproaching, reference = "t1")

        assertTrue(decide(tenMinutes, f, AutomationEngine.Observations(untilSubject = Duration.ofMinutes(9))) is AutomationEngine.Decision.Run)
        assertEquals(
            AutomationEngine.Skip.TriggerMismatch,
            (decide(tenMinutes, f, AutomationEngine.Observations(untilSubject = Duration.ofMinutes(45))) as AutomationEngine.Decision.Skipped).reason
        )
        // And a rule that asked for more notice than the measurement is inside fires on the same fact,
        // which is the whole reason one scan can serve both.
        val hour = rule(trigger = AutomationTrigger.TripWithin(Duration.ofHours(1)))
        assertTrue(decide(hour, f, AutomationEngine.Observations(untilSubject = Duration.ofMinutes(45))) is AutomationEngine.Decision.Run)
    }

    @Test
    fun `a trigger with no threshold is unaffected by an absent measurement`() {
        // Only the two triggers that carry a threshold consult it. A cancellation has no lead, and
        // requiring one would stop it firing at all.
        listOf(
            AutomationTrigger.GatheringCancelled to FactKind.GatheringCancelled,
            AutomationTrigger.GatheringBegins to FactKind.GatheringBegan,
            AutomationTrigger.TripStarts to FactKind.TripStarted,
            AutomationTrigger.TripArrives to FactKind.TripArrived,
            AutomationTrigger.TripCompletes to FactKind.TripCompleted
        ).forEach { (trigger, kind) ->
            val decision = decide(
                rule(trigger = trigger),
                fact(kind = kind, reference = "x1"),
                AutomationEngine.Observations(untilSubject = null)
            )
            assertTrue("$trigger did not run: $decision", decision is AutomationEngine.Decision.Run)
        }
    }
}
