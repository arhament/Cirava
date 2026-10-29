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
    /** A check-in for the rule's owner (docs/adr/0048). Minutes, and a saved-place id to end it on arrival. */
    @Serializable @SerialName("startCheckIn") data class StartCheckIn(val minutes: Long, val arriveAtPlaceId: String? = null) : ActionDto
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

// ---- device-observed facts (Phase 17, gap C) ---------------------------------------------------

/**
 * A fact this phone observed about **its own** account.
 *
 * The subject is deliberately absent. It is the authenticated actor, taken from the session and never
 * from the body: a device that could name its own subject could fire rules about somebody else.
 *
 * No coordinate ever appears here. A place fact carries the place's id in [referenceId] and nothing
 * about where that place is, which is what lets a rule say "when Mum gets home" without the server
 * learning where home is (docs/adr/0046 §9.3).
 *
 * There is no `circleId` either, and that is deliberate rather than an omission: the server expands
 * the fact over the subject's *Active* memberships, because membership is its authority and a device
 * that chose which circles its own movements reached could quietly withhold itself from one.
 */
@Serializable
data class PublishFactRequest(
    /** Idempotency. The same id twice is the same observation, and the execution PK refuses it. */
    val factId: String,
    /** One of [DeviceFactKinds]. Server-produced kinds are refused. */
    val kind: String,
    @Serializable(InstantIso::class) val at: Instant,
    /** The place id, for a place fact. Never a coordinate. */
    val referenceId: String? = null
)

@Serializable
data class PublishFactResponse(
    /** How many of the subject's rules ran. Zero is an ordinary answer, not a failure. */
    val executed: Int,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * The only fact kinds a device may publish.
 *
 * This set exists to be *exclusive*. `TripArrived`, `GatheringBegan` and `TimeReached` are produced
 * by the server from state it already holds, and a device that could post them could make somebody
 * else's rule believe a trip ended or a gathering started. Accepting the whole `FactKind` enum here
 * would have been the easy wiring and a forgery surface.
 */
object DeviceFactKinds {
    const val DRIVING_STARTED = "DrivingStarted"
    const val DRIVING_ENDED = "DrivingEnded"
    const val WALKING_STARTED = "WalkingStarted"
    const val CYCLING_STARTED = "CyclingStarted"
    const val STATIONARY_DETECTED = "StationaryDetected"
    const val PLACE_ENTERED = "PlaceEntered"
    const val PLACE_LEFT = "PlaceLeft"

    val all = setOf(
        DRIVING_STARTED, DRIVING_ENDED, WALKING_STARTED, CYCLING_STARTED,
        STATIONARY_DETECTED, PLACE_ENTERED, PLACE_LEFT
    )

    /** A place fact names a place; an activity fact names nothing. */
    val needingReference = setOf(PLACE_ENTERED, PLACE_LEFT)
}

object FactReasons {
    /** A kind the server produces, or one that is not a fact kind at all. */
    const val KIND_NOT_PUBLISHABLE = "FactKindNotPublishable"
    const val MALFORMED = "FactMalformed"
}
