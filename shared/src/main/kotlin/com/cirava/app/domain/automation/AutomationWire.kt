package com.cirava.app.domain.automation

import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.AutomationDto
import com.cirava.contract.v1.ConditionDto
import com.cirava.contract.v1.TriggerDto
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/**
 * One translation between the rule and its wire form (docs/adr/0046).
 *
 * In `shared` because the app writes rules and the server stores and evaluates them, and two
 * translations would drift — a drift that would land as a rule doing something subtly different from
 * what its author typed. The decode is **total and fallible**: anything the domain would refuse
 * returns null rather than throwing, so a malformed document is a 400 with a reason rather than a 500.
 *
 * The trigger's discriminator is also what V015 denormalises into `trigger_type` for candidate
 * selection, so [triggerType] is the single place that name is decided.
 */
object AutomationWire {

    /** The stable name a trigger is indexed under. Changing one of these is a migration. */
    fun triggerType(trigger: AutomationTrigger): String = when (trigger) {
        is AutomationTrigger.EntersPlace -> "entersPlace"
        is AutomationTrigger.LeavesPlace -> "leavesPlace"
        AutomationTrigger.StartsDriving -> "startsDriving"
        AutomationTrigger.StopsDriving -> "stopsDriving"
        is AutomationTrigger.BecomesActivity -> "becomesActivity"
        AutomationTrigger.TripStarts -> "tripStarts"
        is AutomationTrigger.TripWithin -> "tripWithin"
        AutomationTrigger.TripArrives -> "tripArrives"
        AutomationTrigger.TripCompletes -> "tripCompletes"
        is AutomationTrigger.GatheringSoon -> "gatheringSoon"
        AutomationTrigger.GatheringCancelled -> "gatheringCancelled"
        AutomationTrigger.GatheringBegins -> "gatheringBegins"
        is AutomationTrigger.AtTime -> "atTime"
    }

    // ---- encode -----------------------------------------------------------------------------------

    fun encode(rule: Automation) = AutomationDto(
        automationId = rule.id.value,
        ownerId = rule.owner.value,
        subjectId = rule.subject.value,
        circleId = rule.circleId?.value,
        trigger = encode(rule.trigger),
        conditions = rule.conditions.map(::encode),
        action = encode(rule.action),
        enabled = rule.enabled,
        version = rule.version,
        cooldownSeconds = rule.cooldown.seconds,
        createdAt = rule.createdAt,
        updatedAt = rule.updatedAt
    )

    fun encode(trigger: AutomationTrigger): TriggerDto = when (trigger) {
        is AutomationTrigger.EntersPlace -> TriggerDto.EntersPlace(trigger.placeId)
        is AutomationTrigger.LeavesPlace -> TriggerDto.LeavesPlace(trigger.placeId)
        AutomationTrigger.StartsDriving -> TriggerDto.StartsDriving
        AutomationTrigger.StopsDriving -> TriggerDto.StopsDriving
        is AutomationTrigger.BecomesActivity -> TriggerDto.BecomesActivity(trigger.activity.name)
        AutomationTrigger.TripStarts -> TriggerDto.TripStarts
        is AutomationTrigger.TripWithin -> TriggerDto.TripWithin(trigger.eta.seconds)
        AutomationTrigger.TripArrives -> TriggerDto.TripArrives
        AutomationTrigger.TripCompletes -> TriggerDto.TripCompletes
        is AutomationTrigger.GatheringSoon -> TriggerDto.GatheringSoon(trigger.lead.seconds)
        AutomationTrigger.GatheringCancelled -> TriggerDto.GatheringCancelled
        AutomationTrigger.GatheringBegins -> TriggerDto.GatheringBegins
        is AutomationTrigger.AtTime -> TriggerDto.AtTime(trigger.time.toString(), trigger.days.map { it.name }, trigger.zone)
    }

    fun encode(condition: AutomationCondition): ConditionDto = when (condition) {
        is AutomationCondition.TimeWindow -> ConditionDto.TimeWindow(condition.from.toString(), condition.to.toString(), condition.zone)
        is AutomationCondition.OnDays -> ConditionDto.OnDays(condition.days.map { it.name })
        is AutomationCondition.AboutMember -> ConditionDto.AboutMember(condition.member.value)
        is AutomationCondition.AtPlace -> ConditionDto.AtPlace(condition.placeId)
        is AutomationCondition.IsActivity -> ConditionDto.IsActivity(condition.activity.name)
        AutomationCondition.OnATrip -> ConditionDto.OnATrip
        AutomationCondition.InvitedToGathering -> ConditionDto.InvitedToGathering
        is AutomationCondition.BatteryBelow -> ConditionDto.BatteryBelow(condition.percent)
        AutomationCondition.Charging -> ConditionDto.Charging
    }

    fun encode(action: AutomationAction): ActionDto = when (action) {
        is AutomationAction.Notify -> ActionDto.Notify(action.recipient.value)
        AutomationAction.NotifyCircle -> ActionDto.NotifyCircle
        AutomationAction.RemindMe -> ActionDto.RemindMe
        is AutomationAction.CreateTask -> ActionDto.CreateTask(action.title)
        is AutomationAction.Announce -> ActionDto.Announce(action.text)
        is AutomationAction.SendMessage -> ActionDto.SendMessage(action.body)
        is AutomationAction.StartCheckIn -> ActionDto.StartCheckIn(action.duration.toMinutes(), action.arriveAtPlaceId)
    }

    // ---- decode -----------------------------------------------------------------------------------

    /**
     * Null when the document does not describe a rule the domain would accept.
     *
     * The domain's own `require`s are the validation — there is deliberately no second set of checks
     * here to drift from them. Anything they refuse arrives as null, and the caller turns that into a
     * 400 with a reason rather than a 500.
     */
    fun decode(dto: AutomationDto): Automation? = runCatching {
        Automation(
            id = AutomationId(dto.automationId),
            owner = AccountId(dto.ownerId),
            subject = AccountId(dto.subjectId),
            scope = dto.circleId?.let { AutomationScope.Circle(CircleId(it)) } ?: AutomationScope.Personal,
            trigger = decodeTrigger(dto.trigger) ?: return null,
            conditions = dto.conditions.map { decodeCondition(it) ?: return null },
            action = decodeAction(dto.action) ?: return null,
            enabled = dto.enabled,
            version = dto.version,
            cooldown = Duration.ofSeconds(dto.cooldownSeconds),
            createdAt = dto.createdAt,
            updatedAt = dto.updatedAt
        )
    }.getOrNull()

    /** Builds a rule from the parts a client sent, with the server supplying identity and time. */
    fun build(
        id: String,
        owner: AccountId,
        subject: AccountId,
        circleId: CircleId?,
        trigger: TriggerDto,
        conditions: List<ConditionDto>,
        action: ActionDto,
        cooldownSeconds: Long?,
        now: Instant,
        version: Int = 1
    ): Automation? = runCatching {
        Automation(
            id = AutomationId(id),
            owner = owner,
            subject = subject,
            scope = circleId?.let { AutomationScope.Circle(it) } ?: AutomationScope.Personal,
            trigger = decodeTrigger(trigger) ?: return null,
            conditions = conditions.map { decodeCondition(it) ?: return null },
            action = decodeAction(action) ?: return null,
            version = version,
            cooldown = cooldownSeconds?.let { Duration.ofSeconds(it) } ?: Automation.DEFAULT_COOLDOWN,
            createdAt = now,
            updatedAt = now
        )
    }.getOrNull()

    fun decodeTrigger(dto: TriggerDto): AutomationTrigger? = runCatching {
        when (dto) {
            is TriggerDto.EntersPlace -> AutomationTrigger.EntersPlace(dto.placeId)
            is TriggerDto.LeavesPlace -> AutomationTrigger.LeavesPlace(dto.placeId)
            TriggerDto.StartsDriving -> AutomationTrigger.StartsDriving
            TriggerDto.StopsDriving -> AutomationTrigger.StopsDriving
            is TriggerDto.BecomesActivity -> AutomationTrigger.BecomesActivity(ActivityKind.valueOf(dto.activity))
            TriggerDto.TripStarts -> AutomationTrigger.TripStarts
            is TriggerDto.TripWithin -> AutomationTrigger.TripWithin(Duration.ofSeconds(dto.etaSeconds))
            TriggerDto.TripArrives -> AutomationTrigger.TripArrives
            TriggerDto.TripCompletes -> AutomationTrigger.TripCompletes
            is TriggerDto.GatheringSoon -> AutomationTrigger.GatheringSoon(Duration.ofSeconds(dto.leadSeconds))
            TriggerDto.GatheringCancelled -> AutomationTrigger.GatheringCancelled
            TriggerDto.GatheringBegins -> AutomationTrigger.GatheringBegins
            is TriggerDto.AtTime -> AutomationTrigger.AtTime(
                LocalTime.parse(dto.time),
                dto.days.map { DayOfWeek.valueOf(it) }.toSet(),
                // Validated as a real zone here rather than at use: a rule carrying "Mars/Olympus"
                // would otherwise be stored and then fail closed forever, silently.
                java.time.ZoneId.of(dto.zone).id
            )
        }
    }.getOrNull()

    fun decodeCondition(dto: ConditionDto): AutomationCondition? = runCatching {
        when (dto) {
            is ConditionDto.TimeWindow -> AutomationCondition.TimeWindow(
                LocalTime.parse(dto.from), LocalTime.parse(dto.to), java.time.ZoneId.of(dto.zone).id
            )
            is ConditionDto.OnDays -> AutomationCondition.OnDays(dto.days.map { DayOfWeek.valueOf(it) }.toSet())
            is ConditionDto.AboutMember -> AutomationCondition.AboutMember(AccountId(dto.accountId))
            is ConditionDto.AtPlace -> AutomationCondition.AtPlace(dto.placeId)
            is ConditionDto.IsActivity -> AutomationCondition.IsActivity(ActivityKind.valueOf(dto.activity))
            ConditionDto.OnATrip -> AutomationCondition.OnATrip
            ConditionDto.InvitedToGathering -> AutomationCondition.InvitedToGathering
            is ConditionDto.BatteryBelow -> AutomationCondition.BatteryBelow(dto.percent)
            ConditionDto.Charging -> AutomationCondition.Charging
        }
    }.getOrNull()

    fun decodeAction(dto: ActionDto): AutomationAction? = runCatching {
        when (dto) {
            is ActionDto.Notify -> AutomationAction.Notify(AccountId(dto.accountId))
            ActionDto.NotifyCircle -> AutomationAction.NotifyCircle
            ActionDto.RemindMe -> AutomationAction.RemindMe
            is ActionDto.CreateTask -> AutomationAction.CreateTask(dto.title)
            is ActionDto.Announce -> AutomationAction.Announce(dto.text)
            is ActionDto.SendMessage -> AutomationAction.SendMessage(dto.body)
            is ActionDto.StartCheckIn -> AutomationAction.StartCheckIn(java.time.Duration.ofMinutes(dto.minutes), dto.arriveAtPlaceId)
        }
    }.getOrNull()

    /**
     * Conditions only the device that owns them can answer.
     *
     * A circle rule carrying one is **refused at creation** rather than stored and quietly ignored,
     * because a rule that drops one of its own conditions does something its author did not ask for.
     * A battery level is a device fact, and shipping one so a server could test it would be moving
     * sensitive data for convenience (docs/adr/0046).
     */
    fun isDeviceOnly(condition: AutomationCondition): Boolean = when (condition) {
        is AutomationCondition.BatteryBelow, AutomationCondition.Charging -> true
        is AutomationCondition.AtPlace -> true // a place is device-local by the Phase 15 decision
        else -> false
    }
}
