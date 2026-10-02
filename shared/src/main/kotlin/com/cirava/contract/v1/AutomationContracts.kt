package com.cirava.contract.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Automation on the wire (docs/adr/0046).
 *
 * The rule travels as a **typed** document, not as free-form JSON and not as a string a server has to
 * parse into meaning. Each trigger, condition and action is a sealed case with its own fields, so an
 * unknown kind is a decode failure rather than a rule that silently does nothing — and so adding one
 * is a compile error on both sides of the wire.
 *
 * The polymorphic discriminator is kotlinx's **default** `type`, and that is a correction. It was
 * `kind` first, on the reasoning that `trigger_type` is already a column in V015 — weak reasoning,
 * since that column never appears in JSON, and the cost was immediate: every client would have had to
 * configure a matching `classDiscriminator`, and the first one that did not got a flat 400 with no
 * hint why. A wire format that only works with non-default settings is a wire format with a trap in it.
 */

@Serializable
sealed interface TriggerDto {
    @Serializable @SerialName("entersPlace") data class EntersPlace(val placeId: String) : TriggerDto
    @Serializable @SerialName("leavesPlace") data class LeavesPlace(val placeId: String) : TriggerDto
    @Serializable @SerialName("startsDriving") data object StartsDriving : TriggerDto
    @Serializable @SerialName("stopsDriving") data object StopsDriving : TriggerDto
    /** `ActivityKind`, never Unknown: the absence of evidence is not an event. */
    @Serializable @SerialName("becomesActivity") data class BecomesActivity(val activity: String) : TriggerDto
    @Serializable @SerialName("tripStarts") data object TripStarts : TriggerDto
    @Serializable @SerialName("tripWithin") data class TripWithin(val etaSeconds: Long) : TriggerDto
    @Serializable @SerialName("tripArrives") data object TripArrives : TriggerDto
    @Serializable @SerialName("tripCompletes") data object TripCompletes : TriggerDto
    @Serializable @SerialName("gatheringSoon") data class GatheringSoon(val leadSeconds: Long) : TriggerDto
    @Serializable @SerialName("gatheringCancelled") data object GatheringCancelled : TriggerDto
    @Serializable @SerialName("gatheringBegins") data object GatheringBegins : TriggerDto

    /**
     * [zone] is the rule's own IANA zone, carried rather than assumed. A rule written as "18:00" in
     * Lahore must not fire an hour early because the server runs in UTC — the mistake ADR 0044
     * avoided by keeping the zone a gathering was scheduled in.
     */
    @Serializable @SerialName("atTime") data class AtTime(val time: String, val days: List<String>, val zone: String) : TriggerDto
}

@Serializable
sealed interface ConditionDto {
    @Serializable @SerialName("timeWindow") data class TimeWindow(val from: String, val to: String, val zone: String) : ConditionDto
    @Serializable @SerialName("onDays") data class OnDays(val days: List<String>) : ConditionDto
    @Serializable @SerialName("aboutMember") data class AboutMember(val accountId: String) : ConditionDto
    @Serializable @SerialName("atPlace") data class AtPlace(val placeId: String) : ConditionDto
    @Serializable @SerialName("isActivity") data class IsActivity(val activity: String) : ConditionDto
    @Serializable @SerialName("onATrip") data object OnATrip : ConditionDto
    @Serializable @SerialName("invitedToGathering") data object InvitedToGathering : ConditionDto

    /**
     * Device-only conditions. They appear in the document because a rule carries all of itself, but
     * the **server never evaluates them**: a battery level is a device fact, and shipping one so a
     * server could test it would be moving sensitive data for convenience. A circle rule carrying one
     * is refused at creation rather than quietly ignored (docs/adr/0046).
     */
    @Serializable @SerialName("batteryBelow") data class BatteryBelow(val percent: Int) : ConditionDto

    @Serializable @SerialName("charging") data object Charging : ConditionDto
}

@Serializable
sealed interface ActionDto {
    @Serializable @SerialName("notify") data class Notify(val accountId: String) : ActionDto
    @Serializable @SerialName("notifyCircle") data object NotifyCircle : ActionDto
    @Serializable @SerialName("remindMe") data object RemindMe : ActionDto
    @Serializable @SerialName("createTask") data class CreateTask(val title: String) : ActionDto
    @Serializable @SerialName("announce") data class Announce(val text: String) : ActionDto
    @Serializable @SerialName("sendMessage") data class SendMessage(val body: String) : ActionDto
}

/** A rule as the client sends it. The server supplies id, version and timestamps. */
@Serializable
data class CreateAutomationRequest(
    /** The client's own id, so a retried create is the same rule rather than a second one. */
    val automationId: String,
    /** Null for a personal rule. */
    val circleId: String? = null,
    /** Whose facts to listen to. Defaults to the caller on a personal rule. */
    val subjectId: String? = null,
    val trigger: TriggerDto,
    val conditions: List<ConditionDto> = emptyList(),
    val action: ActionDto,
    val cooldownSeconds: Long? = null
)

/** An edit. Carries the version it is editing, so two phones cannot silently overwrite each other. */
@Serializable
data class UpdateAutomationRequest(
    val ifVersion: Int,
    val trigger: TriggerDto,
    val conditions: List<ConditionDto> = emptyList(),
    val action: ActionDto,
    val cooldownSeconds: Long? = null
)

@Serializable
data class SetAutomationEnabledRequest(val enabled: Boolean)

@Serializable
data class AutomationDto(
    val automationId: String,
    val ownerId: String,
    val subjectId: String,
    val circleId: String? = null,
    val trigger: TriggerDto,
    val conditions: List<ConditionDto> = emptyList(),
    val action: ActionDto,
    val enabled: Boolean,
    val version: Int,
    val cooldownSeconds: Long,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant
)

@Serializable
data class AutomationsResponse(
    val automations: List<AutomationDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class AutomationResponseBody(
    val automation: AutomationDto,
    /** True when this create was answered from an existing rule rather than making a new one. */
    val duplicate: Boolean = false,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * One thing a rule did, or deliberately did not do.
 *
 * A **denial is a record**, not a silence. "It was refused because the consent was withdrawn" is the
 * answer to "why did nothing happen", and the two-device gate reads exactly this.
 */
@Serializable
data class AutomationExecutionDto(
    val automationId: String,
    val version: Int,
    val factId: String,
    /** "Executed", or the engine's skip reason, or "Denied". */
    val outcome: String,
    val chainId: String,
    val depth: Int,
    @Serializable(InstantIso::class) val at: Instant
)

@Serializable
data class AutomationExecutionsResponse(
    val executions: List<AutomationExecutionDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

object AutomationLimits {
    const val MAX_PER_OWNER = 50
    const val MAX_HISTORY = 100
    const val DEFAULT_HISTORY = 30

    /** How long an execution record is kept. Long enough to answer "why did that happen last week". */
    const val EXECUTION_RETENTION_DAYS = 30L
}

object AutomationReasons {
    const val MALFORMED = "AutomationMalformed"
    const val NOT_FOUND = "AutomationNotFound"
    const val TOO_MANY = "AutomationTooMany"
    const val STALE_EDIT = "AutomationStaleEdit"

    /**
     * A circle rule carrying a condition only a device can evaluate. Refused rather than ignored: a
     * rule that silently drops one of its own conditions does something its author did not ask for.
     */
    const val DEVICE_ONLY_CONDITION = "AutomationDeviceOnlyCondition"
}

/** The outcomes an execution record can hold, so client and server agree on the vocabulary. */
object AutomationOutcomes {
    const val EXECUTED = "Executed"

    /** The engine allowed it and the evaluator refused: the consent it needed was not there. */
    const val DENIED = "Denied"
}
