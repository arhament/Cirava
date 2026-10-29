package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.permission.Action
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * The pipeline, with every stage explicit (docs/adr/0046 §37):
 *
 * ```
 * fact → candidates → trigger match → conditions → authorization → idempotency → cooldown → action
 * ```
 *
 * Only the middle is here. Candidate selection is an indexed query and belongs to the server;
 * authorization is the shared `PermissionEvaluator` against rows; the action belongs to whichever
 * system already does that thing. What this file owns is the part that must be identical on the
 * device and the server, and therefore testable without either.
 *
 * ## Why the order is not negotiable
 *
 * Authorization comes **after** conditions and **before** idempotency. After conditions, because
 * evaluating a rule that was never going to fire would read consent for no reason. Before
 * idempotency, because recording an execution that was refused is how a denial becomes permanent —
 * the rule would never be tried again for that fact, and a consent restored a minute later would
 * never be noticed.
 */
object AutomationEngine {

    /** Why a fact did not become an action. Every one of these is recorded, not swallowed. */
    enum class Skip {
        /** The rule is off. */
        Disabled,

        /** The fact is not one this trigger listens to. */
        WrongFact,

        /** The fact is about somebody this rule does not watch. */
        WrongSubject,

        /** The fact is in a different circle. */
        WrongCircle,

        /** The trigger listens to this fact kind but not to this particular one — a different place, say. */
        TriggerMismatch,

        /** A condition did not hold. */
        ConditionFailed,

        /**
         * Already done for this fact and this version of this rule. Not a failure: this is the
         * guarantee that a retry, a redelivered push or two instances of the maintenance pass cannot
         * produce two notifications.
         */
        AlreadyExecuted,

        /** Fired too recently. */
        CoolingDown,

        /** The chain has gone as deep as it may. */
        TooDeep
    }

    /**
     * What the engine decided. [Run] carries the action's own permission so the caller cannot forget
     * to check it — there is no way to reach an action from here without being handed the question
     * that must be asked about it first.
     */
    sealed interface Decision {
        data class Run(val rule: Automation, val fact: ActivityFact, val requires: Action?) : Decision
        data class Skipped(val reason: Skip) : Decision
    }

    /**
     * Facts the engine can read without going anywhere: the device's own state, and whatever the
     * caller already loaded. A condition that needed something not here would be a trigger in
     * disguise and is refused at the type level by [AutomationCondition] having no such case.
     */
    data class Observations(
        val activity: ActivityKind? = null,
        val atPlaceIds: Set<String> = emptySet(),
        val onATrip: Boolean = false,
        val invitedToGathering: Boolean? = null,
        val batteryPercent: Int? = null,
        val charging: Boolean? = null,
        /** When this rule last ran, for the cooldown. Null means never. */
        val lastRunAt: Instant? = null,
        /** Whether this exact (rule, version, fact) has already been executed. */
        val alreadyExecuted: Boolean = false,
        /**
         * How long until the thing the fact is about happens: a gathering starting, a trip arriving.
         *
         * Here rather than on the fact because it is the **observer's** measurement at the moment of
         * asking, not a property of the event. Null means it could not be measured, and a trigger that
         * needs it then fails to match rather than matching on kind alone.
         */
        val untilSubject: Duration? = null
    )

    /**
     * Decides what a fact means for one rule.
     *
     * Pure, and deliberately so: the same function runs on the device for a battery condition and on
     * the server for a circle rule, and a subsystem whose answer depended on where it ran would be
     * impossible to reason about.
     */
    fun decide(rule: Automation, fact: ActivityFact, observations: Observations, now: Instant): Decision {
        if (!rule.enabled) return Decision.Skipped(Skip.Disabled)

        // Depth before anything else: a chain that has run away must stop even if everything else
        // about this fact is valid. Checked before the action, never after it (docs/adr/0046).
        if (fact.isTooDeep) return Decision.Skipped(Skip.TooDeep)

        if (!rule.listensTo(fact.kind)) return Decision.Skipped(Skip.WrongFact)
        if (fact.subject != rule.subject) return Decision.Skipped(Skip.WrongSubject)
        rule.circleId?.let { if (fact.circleId != it) return Decision.Skipped(Skip.WrongCircle) }

        if (!triggerMatches(rule.trigger, fact, observations)) return Decision.Skipped(Skip.TriggerMismatch)
        if (!conditionsHold(rule, fact, observations, now)) return Decision.Skipped(Skip.ConditionFailed)

        // Authorization is the caller's to perform, and it happens here in the order: after the
        // conditions, before the record. The engine hands back what must be asked.
        val requires = permissionFor(rule.action)

        if (observations.alreadyExecuted) return Decision.Skipped(Skip.AlreadyExecuted)
        if (isCoolingDown(rule, observations.lastRunAt, now)) return Decision.Skipped(Skip.CoolingDown)

        return Decision.Run(rule, fact, requires)
    }

    /**
     * The permission the **action** needs — not `ExecuteAutomation`.
     *
     * This is decision 10 in one function. A rule that would reveal a location is checked for
     * `ViewLocation`; one that would message is checked for `SendMessage`. Checking only
     * `ExecuteAutomation` would make a rule a standing grant, which is the single thing this
     * subsystem must never become.
     *
     * Null means the action touches nobody but the owner — a reminder to themselves — and so there is
     * nothing to ask. Null is not "allowed": it is "no third party is involved".
     */
    fun permissionFor(action: AutomationAction): Action? = when (action) {
        // Notifying somebody is reaching them. The circle's own rule for that is what decides.
        is AutomationAction.Notify -> Action.ViewCircle
        AutomationAction.NotifyCircle -> Action.ViewCircle
        AutomationAction.RemindMe -> null
        is AutomationAction.CreateTask -> Action.ManageTask
        is AutomationAction.Announce -> Action.CreateAnnouncement
        is AutomationAction.SendMessage -> Action.SendMessage
        // The check-in is the owner's own act on the rule's circle, asked again inside SafetyService.
        is AutomationAction.StartCheckIn -> Action.StartSafetySession
    }

    /** The identity an execution is recorded under. Rule, version and fact — the uniqueness key. */
    fun executionKey(rule: Automation, fact: ActivityFact): String = "${rule.id.value}:${rule.version}:${fact.factId}"

    private fun isCoolingDown(rule: Automation, lastRunAt: Instant?, now: Instant): Boolean {
        if (rule.cooldown.isZero) return false
        val last = lastRunAt ?: return false
        return Duration.between(last, now) < rule.cooldown
    }

    /**
     * Whether this particular fact is the one the trigger meant, beyond sharing a kind.
     *
     * `PlaceEntered` for the wrong place and `GatheringStartingSoon` with the wrong lead both arrive
     * as the right kind, so kind alone is not a match.
     *
     * The lead and the ETA were the bug this doc comment described and the code did not do: both were
     * decided by kind alone, so a rule asking for half an hour's notice fired on a fact emitted for a
     * rule asking for two hours. It went unnoticed because nothing in the product emitted either fact
     * until the gathering triggers were wired. They are now compared against
     * [Observations.untilSubject], and a measurement that is missing does **not** match — a rule that
     * fires when its own threshold could not be evaluated is a rule doing something nobody asked for.
     */
    private fun triggerMatches(trigger: AutomationTrigger, fact: ActivityFact, o: Observations): Boolean = when (trigger) {
        is AutomationTrigger.EntersPlace -> fact.referenceId == trigger.placeId
        is AutomationTrigger.LeavesPlace -> fact.referenceId == trigger.placeId
        is AutomationTrigger.GatheringSoon -> o.untilSubject?.let { it <= trigger.lead } == true
        is AutomationTrigger.TripWithin -> o.untilSubject?.let { it <= trigger.eta } == true
        // Everything else is decided by kind, which `listensTo` has already checked. Written out
        // rather than defaulted to `true`, so adding a trigger that needs a reference is a compile
        // error here instead of a rule that silently fires on everything.
        AutomationTrigger.StartsDriving,
        AutomationTrigger.StopsDriving,
        is AutomationTrigger.BecomesActivity,
        AutomationTrigger.TripStarts,
        AutomationTrigger.TripArrives,
        AutomationTrigger.TripCompletes,
        AutomationTrigger.GatheringCancelled,
        AutomationTrigger.GatheringBegins,
        is AutomationTrigger.AtTime -> true
    }

    /**
     * Every condition must hold. A condition the caller could not observe fails **closed** — it does
     * not hold — because a rule that fires when its own test could not be evaluated is a rule that
     * does something its author did not ask for.
     */
    private fun conditionsHold(rule: Automation, fact: ActivityFact, o: Observations, now: Instant): Boolean =
        rule.conditions.all { condition ->
            when (condition) {
                is AutomationCondition.TimeWindow ->
                    runCatching { condition.holds(fact.at.atZone(ZoneId.of(condition.zone)).toLocalTime()) }.getOrDefault(false)
                is AutomationCondition.OnDays ->
                    // The rule's own zone is on the trigger when there is one; a day condition without
                    // one is read in the window's zone if present, else UTC — stated rather than
                    // guessed, and the builder always supplies one.
                    runCatching { fact.at.atZone(zoneOf(rule)).dayOfWeek in condition.days }.getOrDefault(false)
                is AutomationCondition.AboutMember -> fact.subject == condition.member
                is AutomationCondition.AtPlace -> condition.placeId in o.atPlaceIds
                is AutomationCondition.IsActivity -> o.activity == condition.activity
                AutomationCondition.OnATrip -> o.onATrip
                AutomationCondition.InvitedToGathering -> o.invitedToGathering == true
                is AutomationCondition.BatteryBelow -> o.batteryPercent?.let { it < condition.percent } ?: false
                AutomationCondition.Charging -> o.charging == true
            }
        }

    /** The zone a rule reads days in: its trigger's, then a window's, then UTC. */
    private fun zoneOf(rule: Automation): ZoneId {
        val named = (rule.trigger as? AutomationTrigger.AtTime)?.zone
            ?: rule.conditions.filterIsInstance<AutomationCondition.TimeWindow>().firstOrNull()?.zone
        return named?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.of("UTC")
    }
}
