package com.cirava.app.domain.activity

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * A product-level fact: something that happened, stated in words a person would recognise
 * (docs/adr/0046).
 *
 * This is the boundary between driving intelligence and automation, and it is deliberately narrow.
 * Automation consumes facts and knows nothing about classifiers; the classifier produces facts and
 * knows nothing about rules. Nothing here is a classifier internal — no `MovementLevel`, no
 * `EvidenceReason`, no certainty band — because exposing those would make every future tuning change a
 * breaking change to rules people have already written.
 *
 * ## Why a fact carries an identity, a chain and a depth
 *
 * [factId] is stable for the occurrence, so "did we already act on this" is a database constraint
 * rather than a guess. The same trigger arriving twice — a retry, a redelivered push, two instances of
 * the maintenance pass — must not produce two notifications, and Phase 16 settled that the way to
 * guarantee that is a unique index, not care.
 *
 * [chainId] and [depth] exist because an action can produce a fact. An announcement that fires a rule
 * that changes state that fires the first rule again must terminate, and it terminates on depth rather
 * than on anybody noticing.
 */
data class ActivityFact(
    /** Stable for this occurrence. Two deliveries of the same happening share it. */
    val factId: String,
    val kind: FactKind,
    /** Whose activity, trip or gathering this is about. */
    val subject: AccountId,
    /** The circle it is visible in, when it is about one. Null for a purely personal fact. */
    val circleId: CircleId? = null,
    val at: Instant,
    /**
     * The chain this fact belongs to. A fact produced by an action inherits the chain of the fact that
     * caused that action; a fact observed from the world starts its own.
     */
    val chainId: String = factId,
    /** How many actions deep this chain already is. See [MAX_DEPTH]. */
    val depth: Int = 0,
    /**
     * The subject of the fact, when it names something: a place id, a gathering id, a trip id. **Never
     * a coordinate** — a place travels as its id precisely so a routine cannot be reconstructed from a
     * fact stream (docs/adr/0046).
     */
    val referenceId: String? = null
) {
    init {
        require(factId.isNotBlank()) { "a fact has an id" }
        require(depth >= 0) { "depth counts upward from zero" }
        require(kind !in KINDS_NEEDING_REFERENCE || referenceId != null) {
            "$kind names something, so it must carry its reference"
        }
    }

    /** True when this chain has gone far enough. Checked before an action, never after. */
    val isTooDeep: Boolean get() = depth >= MAX_DEPTH

    /** The fact an action produces, one step deeper in the same chain. */
    fun caused(factId: String, kind: FactKind, at: Instant, referenceId: String? = null) = ActivityFact(
        factId = factId, kind = kind, subject = subject, circleId = circleId, at = at,
        chainId = chainId, depth = depth + 1, referenceId = referenceId
    )

    companion object {
        /**
         * Three actions deep is as far as a chain goes. Chosen rather than derived: the useful cases
         * are one action and occasionally two (a rule that announces, and a rule that reacts to
         * announcements), so three leaves room without letting a loop run long enough to notify anyone
         * repeatedly.
         */
        const val MAX_DEPTH = 3

        val KINDS_NEEDING_REFERENCE = setOf(
            FactKind.PlaceEntered, FactKind.PlaceLeft,
            FactKind.TripStarted, FactKind.TripApproaching, FactKind.TripArrived, FactKind.TripCompleted,
            FactKind.GatheringStartingSoon, FactKind.GatheringCancelled, FactKind.GatheringBegan
        )
    }
}

/**
 * The vocabulary. Only kinds with a real producer exist, the same rule
 * [com.cirava.app.domain.event.EventCategory] follows — a fact nothing emits is a promise to users
 * that nothing keeps.
 */
enum class FactKind {
    // ---- activity, from the device's own classifier ---------------------------------------------
    DrivingStarted,
    DrivingEnded,
    WalkingStarted,
    CyclingStarted,
    StationaryDetected,

    // ---- places, evaluated on the device that owns the place ------------------------------------
    /** Names the place by id. The coordinate stays on the device that owns it. */
    PlaceEntered,
    PlaceLeft,

    // ---- trips and gatherings, from the server, which already holds both -----------------------
    TripStarted,
    /** The ETA crossed a threshold a rule asked about. */
    TripApproaching,
    TripArrived,
    TripCompleted,
    GatheringStartingSoon,
    GatheringCancelled,
    GatheringBegan,

    // ---- time, from the maintenance pass --------------------------------------------------------
    TimeReached
}

/**
 * Turns an activity transition into the fact it means, or null when it means nothing worth telling
 * anybody.
 *
 * Deliberately not total. A transition *to* [ActivityKind.Unknown] produces no fact, because the
 * absence of evidence is not an event — a rule that fired on "we stopped knowing" would fire on a
 * tunnel, a flat battery and a closed app, and would be read by its owner as something having happened.
 */
object ActivityFacts {

    fun of(transition: ActivityTransition, subject: AccountId, circleId: CircleId?, factId: String): ActivityFact? {
        val kind = when (transition.to) {
            ActivityKind.Driving -> FactKind.DrivingStarted
            ActivityKind.Walking -> FactKind.WalkingStarted
            ActivityKind.Cycling -> FactKind.CyclingStarted
            ActivityKind.Stationary -> FactKind.StationaryDetected
            ActivityKind.Unknown -> return null
        }
        return ActivityFact(factId = factId, kind = kind, subject = subject, circleId = circleId, at = transition.at)
    }

    /**
     * The extra fact a transition *out of* driving means, when there is one.
     *
     * Separate from [of] because one transition can mean two things to a rule author: "Ali started
     * walking" and "Ali stopped driving" are different sentences, and somebody writing "tell me when
     * Dad stops driving" should not have to enumerate every state he might stop into. Driving → Unknown
     * yields nothing, for the same reason as above: a tunnel is not an arrival.
     */
    fun endedDriving(transition: ActivityTransition, subject: AccountId, circleId: CircleId?, factId: String): ActivityFact? =
        if (transition.from == ActivityKind.Driving && transition.to != ActivityKind.Unknown) {
            ActivityFact(factId = factId, kind = FactKind.DrivingEnded, subject = subject, circleId = circleId, at = transition.at)
        } else {
            null
        }
}
