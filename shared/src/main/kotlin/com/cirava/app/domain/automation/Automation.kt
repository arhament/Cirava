package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/**
 * A rule somebody wrote: when this happens, if these hold, do that (docs/adr/0046).
 *
 * ## Why this is a bounded sentence and not an expression tree
 *
 * Trigger, plus an **AND-list** of conditions, plus one action. No nesting, no operators, no
 * scripting. A person has to be able to read their own rule and work out why it did or did not fire,
 * and an expression language makes that impossible for exactly the people this product is for. The
 * cost is real — some rules cannot be expressed — and it is the right cost: a rule nobody can debug is
 * worse than a rule nobody can write.
 *
 * ## A rule is an intent, never a grant
 *
 * Creating a rule gives it nothing. At execution the engine asks the shared `PermissionEvaluator` for
 * the permission the **action** needs, against rows as they are at that moment. "When Mum gets home,
 * show me her location" acquires no location access by existing; if her grant is withdrawn afterwards,
 * the execution fails and is recorded as denied. This is the most important property in the subsystem
 * and the two-device gate exists to prove it.
 */
@JvmInline
value class AutomationId(val value: String) {
    init {
        require(value.isNotBlank()) { "an automation has an id" }
    }
}

/** Who the rule belongs to and who it can act within. */
sealed interface AutomationScope {
    /** The owner's own: triggers about them, actions to them. Needs no circle. */
    data object Personal : AutomationScope

    /**
     * A circle's. The owner still owns it, but its triggers may be about other members and its
     * actions may reach them — which is why every execution re-checks membership and consent.
     */
    data class Circle(val circleId: CircleId) : AutomationScope
}

/**
 * What starts a rule. Each case names the facts it accepts, so matching is a comparison rather than a
 * string lookup, and adding a trigger is a compile error everywhere it must be handled.
 */
sealed interface AutomationTrigger {

    /** The fact kinds this trigger responds to. Empty is impossible: a trigger with no fact never fires. */
    val factKinds: Set<FactKind>

    /** A place this device owns, by id. Never a coordinate: the coordinate stays on that device. */
    data class EntersPlace(val placeId: String) : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.PlaceEntered)
    }

    data class LeavesPlace(val placeId: String) : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.PlaceLeft)
    }

    /** "When I start driving". The subject is the rule's [Automation.subject]. */
    data object StartsDriving : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.DrivingStarted)
    }

    /**
     * "When I stop driving" — one trigger, not three. `DrivingEnded` exists precisely so a rule author
     * need not enumerate walking, cycling and stationary.
     */
    data object StopsDriving : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.DrivingEnded)
    }

    data class BecomesActivity(val activity: ActivityKind) : AutomationTrigger {
        init {
            require(activity != ActivityKind.Unknown) {
                "there is no trigger for becoming Unknown: the absence of evidence is not an event"
            }
        }

        override val factKinds
            get() = setOf(
                when (activity) {
                    ActivityKind.Driving -> FactKind.DrivingStarted
                    ActivityKind.Walking -> FactKind.WalkingStarted
                    ActivityKind.Cycling -> FactKind.CyclingStarted
                    ActivityKind.Stationary -> FactKind.StationaryDetected
                    ActivityKind.Unknown -> error("unreachable: refused by init")
                }
            )
    }

    data object TripStarts : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.TripStarted)
    }

    /** "When my trip is ten minutes from arriving." The threshold is the rule's, not the server's. */
    data class TripWithin(val eta: Duration) : AutomationTrigger {
        init {
            require(!eta.isNegative && !eta.isZero && eta <= MAX_ETA) { "an ETA threshold is between a minute and $MAX_ETA" }
        }

        override val factKinds get() = setOf(FactKind.TripApproaching)

        companion object {
            /**
             * Four hours. The first cap was an hour, which a test exposed as arbitrary: "tell them
             * when I am ninety minutes away" is an ordinary thing to want on a long drive. Bounded
             * all the same, because past a few hours an ETA is a guess and a rule firing on it would
             * be acting on one.
             */
            val MAX_ETA: Duration = Duration.ofHours(4)
        }
    }

    data object TripArrives : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.TripArrived)
    }

    data object TripCompletes : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.TripCompleted)
    }

    /** "When dinner starts in 30 minutes." */
    data class GatheringSoon(val lead: Duration) : AutomationTrigger {
        init {
            require(!lead.isNegative && lead <= MAX_LEAD) { "a gathering reminder leads by at most a day" }
        }

        override val factKinds get() = setOf(FactKind.GatheringStartingSoon)

        companion object {
            val MAX_LEAD: Duration = Duration.ofDays(1)
        }
    }

    data object GatheringCancelled : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.GatheringCancelled)
    }

    data object GatheringBegins : AutomationTrigger {
        override val factKinds get() = setOf(FactKind.GatheringBegan)
    }

    /**
     * "At 18:00 on weekdays." The zone is the rule's own, stored with it, because a rule written in
     * Lahore must not fire an hour early because the server runs in UTC — the same mistake ADR 0044
     * avoided by keeping the zone a gathering was scheduled in.
     */
    data class AtTime(val time: LocalTime, val days: Set<DayOfWeek>, val zone: String) : AutomationTrigger {
        init {
            require(days.isNotEmpty()) { "a time trigger needs at least one day" }
            require(zone.isNotBlank()) { "a time trigger carries the zone it was written in" }
        }

        override val factKinds get() = setOf(FactKind.TimeReached)
    }
}

/**
 * An extra test, evaluated after the trigger matched. A bounded list, combined with AND only.
 *
 * Every case is answerable from facts the engine already holds or can read in one query. A condition
 * that needed a new permission, a new table or an unbounded scan would be a trigger in disguise.
 */
sealed interface AutomationCondition {

    /** "After 18:00", "between 08:00 and 09:00". Spans midnight when [from] is after [to]. */
    data class TimeWindow(val from: LocalTime, val to: LocalTime, val zone: String) : AutomationCondition {
        init {
            require(from != to) { "a window from a time to itself is either everything or nothing; say which" }
            require(zone.isNotBlank()) { "a window carries the zone it was written in" }
        }

        /** True when [at] falls inside the window. A window that spans midnight is two ranges. */
        fun holds(at: LocalTime): Boolean =
            if (from < to) at >= from && at < to else at >= from || at < to
    }

    data class OnDays(val days: Set<DayOfWeek>) : AutomationCondition {
        init {
            require(days.isNotEmpty()) { "a day condition that matches no day can never hold" }
        }
    }

    /** "…and it was Mum." Restricts which subject's fact counts. */
    data class AboutMember(val member: AccountId) : AutomationCondition

    /** "…and they are at home." The place stays an id. */
    data class AtPlace(val placeId: String) : AutomationCondition

    data class IsActivity(val activity: ActivityKind) : AutomationCondition

    /** "…and they are on a trip." */
    data object OnATrip : AutomationCondition

    /** "…and I am invited to it." Only meaningful for a gathering trigger. */
    data object InvitedToGathering : AutomationCondition

    /**
     * "…and my battery is under 20%." Evaluated **on the device**, never sent to the server: a battery
     * level is a device fact, and shipping it so a server could test it would be moving sensitive data
     * for convenience (docs/adr/0046).
     */
    data class BatteryBelow(val percent: Int) : AutomationCondition {
        init {
            require(percent in 1..99) { "a battery threshold is a percentage strictly between empty and full" }
        }
    }

    data object Charging : AutomationCondition
}

/** What the rule does. Each one is something Cirava can already do, through the system that owns it. */
sealed interface AutomationAction {

    /** A notification to one person, through the existing notification pipeline. */
    data class Notify(val recipient: AccountId) : AutomationAction

    /** A notification to the rule's whole circle. Only valid on a circle-scoped rule. */
    data object NotifyCircle : AutomationAction

    /** A reminder to the owner themselves. The cheapest useful action, and the safest. */
    data object RemindMe : AutomationAction

    /** A planner task in the rule's circle, through the existing planner. */
    data class CreateTask(val title: String) : AutomationAction {
        init {
            require(title.isNotBlank() && title.length <= MAX_TITLE) { "a task title is 1 to $MAX_TITLE characters" }
        }

        companion object {
            const val MAX_TITLE = 120
        }
    }

    /** A circle announcement, through the existing planner. */
    data class Announce(val text: String) : AutomationAction {
        init {
            require(text.isNotBlank() && text.length <= MAX_TEXT) { "an announcement is 1 to $MAX_TEXT characters" }
        }

        companion object {
            const val MAX_TEXT = 280
        }
    }

    /**
     * Start a check-in for the rule's owner, told to the rule's circle (docs/adr/0048). Ends by the
     * owner's "I'm okay", or on arriving at [arriveAtPlaceId] when given; misses its deadline as any
     * check-in does. Never raises or resolves an alert itself.
     */
    data class StartCheckIn(val duration: Duration, val arriveAtPlaceId: String? = null) : AutomationAction {
        init {
            require(duration >= com.cirava.app.domain.safety.SafetySession.MIN_DURATION && duration <= com.cirava.app.domain.safety.SafetySession.MAX_DURATION) {
                "a check-in runs between five minutes and a day"
            }
            require(arriveAtPlaceId == null || arriveAtPlaceId.isNotBlank()) { "a watched place needs an id" }
        }
    }

    /** A message into the circle's conversation, through the existing messaging system. */
    data class SendMessage(val body: String) : AutomationAction {
        init {
            require(body.isNotBlank() && body.length <= MAX_BODY) { "a message is 1 to $MAX_BODY characters" }
        }

        companion object {
            const val MAX_BODY = 500
        }
    }
}

/**
 * A rule, versioned.
 *
 * [version] exists because a rule edited while an execution is in flight must not change what that
 * execution was authorized for. It is part of the execution's identity, so editing a rule does not
 * let a fact already acted on be acted on again, and does not let an in-flight action inherit the new
 * rule's permissions.
 */
data class Automation(
    val id: AutomationId,
    /** Who wrote it. Deletion, editing and disabling are theirs. */
    val owner: AccountId,
    /**
     * Whose facts it listens to. Usually the owner; on a circle rule it may be another member, which
     * is why execution re-checks that member's standing and consent every time.
     */
    val subject: AccountId,
    val scope: AutomationScope,
    val trigger: AutomationTrigger,
    val conditions: List<AutomationCondition> = emptyList(),
    val action: AutomationAction,
    val enabled: Boolean = true,
    val version: Int = 1,
    /** Not again within this window, however many facts arrive. Zero means no cooldown. */
    val cooldown: Duration = DEFAULT_COOLDOWN,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(version >= 1) { "versions start at one" }
        require(conditions.size <= MAX_CONDITIONS) { "a rule has at most $MAX_CONDITIONS conditions" }
        require(!cooldown.isNegative) { "a cooldown cannot run backwards" }
        require(conditions.distinct().size == conditions.size) { "a repeated condition is either a mistake or a no-op" }
        // A circle action needs a circle. Caught here rather than at execution, because a rule that
        // can never run is a rule somebody wrote by accident and should be told about immediately.
        require(scope is AutomationScope.Circle || action !is AutomationAction.NotifyCircle) {
            "only a circle rule can notify a circle"
        }
        require(scope is AutomationScope.Circle || action !is AutomationAction.Announce) {
            "only a circle rule can announce"
        }
        require(scope is AutomationScope.Circle || action !is AutomationAction.CreateTask) {
            "only a circle rule can create a task"
        }
        require(scope is AutomationScope.Circle || action !is AutomationAction.SendMessage) {
            "only a circle rule can send a message"
        }
        require(scope is AutomationScope.Circle || subject == owner) {
            "a personal rule is about its own owner"
        }
        // "Nobody can start a check-in for you" (docs/adr/0048): the circle is its audience, and the
        // person checked on is the person who wrote the rule.
        require(action !is AutomationAction.StartCheckIn || (scope is AutomationScope.Circle && subject == owner)) {
            "a check-in rule is a circle rule about its own owner"
        }
    }

    val circleId: CircleId? get() = (scope as? AutomationScope.Circle)?.circleId

    /** Whether a fact of this kind could possibly match. The first and cheapest filter. */
    fun listensTo(kind: FactKind): Boolean = kind in trigger.factKinds

    /** An edit produces a new version, never a mutation in place. */
    fun edited(
        trigger: AutomationTrigger = this.trigger,
        conditions: List<AutomationCondition> = this.conditions,
        action: AutomationAction = this.action,
        cooldown: Duration = this.cooldown,
        at: Instant
    ) = copy(trigger = trigger, conditions = conditions, action = action, cooldown = cooldown, version = version + 1, updatedAt = at)

    /** Enabling or disabling is not an edit: it must not invalidate executions already recorded. */
    fun setEnabled(enabled: Boolean, at: Instant) = copy(enabled = enabled, updatedAt = at)

    /**
     * A rule is a sentence about a family's habits, so it never appears in a log (docs/adr/0046).
     * Identifiers, a version and shapes — never a place, a title, a message or a time.
     */
    override fun toString(): String =
        "Automation(id=$id, v=$version, enabled=$enabled, trigger=${trigger::class.simpleName}, conditions=${conditions.size}, action=${action::class.simpleName})"

    companion object {
        const val MAX_CONDITIONS = 5

        /**
         * Ten minutes, unless the author says otherwise. Chosen because the common mistake is a rule
         * that fires on something which recurs faster than its author imagined — arriving at a place
         * whose boundary the GPS straddles, or a drive that pauses at a junction — and the cost of
         * that mistake is a notification storm aimed at somebody else.
         */
        val DEFAULT_COOLDOWN: Duration = Duration.ofMinutes(10)
    }
}
