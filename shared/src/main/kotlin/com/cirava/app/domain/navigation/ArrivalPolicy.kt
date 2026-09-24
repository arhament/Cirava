package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import java.time.Instant

/** What Cirava is willing to say about arriving. Three answers, because two would force a guess. */
enum class ArrivalState {
    /** Not near enough, or near but still moving through. */
    Approaching,

    /** Confirmed arrived: inside the radius, settled, and seen there more than once. */
    Arrived,

    /** Near the destination but the evidence does not support a claim — poor accuracy, or a stale fix. */
    Uncertain
}

/**
 * One reading offered to the arrival policy.
 */
data class ArrivalEvidence(
    val position: Coordinate,
    val accuracyMeters: Float?,
    val capturedAt: Instant,
    /** Whether the engine considers the device stationary. Null when it cannot tell. */
    val stationary: Boolean?
)

/**
 * What the policy has concluded so far. Carried between readings because arrival is a
 * *sequence* judgement, not a single comparison: this is what stops a fix that jitters
 * across the boundary from firing arrival repeatedly (docs/adr/0043, phase brief §15).
 */
data class ArrivalAssessment(
    val state: ArrivalState = ArrivalState.Approaching,
    val consecutiveInside: Int = 0,
    val metresAway: Int? = null,
    val decidedAt: Instant? = null
) {
    val hasArrived: Boolean get() = state == ArrivalState.Arrived
}

/**
 * Arrival, with hysteresis and without arbitrary constants pretending to be physics.
 *
 * - The radius is the destination's own [radiusMeters] widened by the fix's accuracy, so
 *   a 60 m fix is not judged against a 25 m circle.
 * - Arrival needs [confirmations] consecutive readings inside that radius, so a single
 *   outlier cannot arrive for the person.
 * - Arrival additionally needs the device to be stationary when the engine can tell;
 *   driving straight past the door is not arriving.
 * - Once [ArrivalState.Arrived], the assessment is **sticky**: further readings never
 *   re-decide it, so no second arrival event can fire as GPS wanders.
 * - A fix older than [maxFixAgeSeconds], or one whose accuracy is worse than
 *   [maxUsableAccuracyMeters], yields [ArrivalState.Uncertain] rather than a claim —
 *   and leaving the radius resets the count so the next arrival must be earned again.
 */
data class ArrivalPolicy(
    val radiusMeters: Int = 60,
    val confirmations: Int = 2,
    val requireStationary: Boolean = true,
    val maxUsableAccuracyMeters: Float = 120f,
    val maxFixAgeSeconds: Long = 120,
    /** Leaving by more than the radius plus this margin counts as leaving, not as jitter. */
    val exitMarginMeters: Int = 25
) {
    init {
        require(radiusMeters > 0) { "an arrival radius must be positive" }
        require(confirmations >= 1) { "arrival needs at least one reading" }
        require(maxUsableAccuracyMeters > 0f) { "usable accuracy must be positive" }
        require(maxFixAgeSeconds > 0) { "a fix age limit must be positive" }
        require(exitMarginMeters >= 0) { "an exit margin cannot be negative" }
    }

    fun assess(
        previous: ArrivalAssessment,
        destination: Coordinate,
        evidence: ArrivalEvidence,
        now: Instant
    ): ArrivalAssessment {
        // Arrived is final for this trip: the person got there, and GPS drift afterwards is not news.
        if (previous.hasArrived) return previous

        val distance = evidence.position.distanceMetersTo(destination)
        val metresAway = distance.toInt()
        val ageSeconds = java.time.Duration.between(evidence.capturedAt, now).seconds
        val accuracy = evidence.accuracyMeters

        val unusable = ageSeconds > maxFixAgeSeconds || (accuracy != null && accuracy > maxUsableAccuracyMeters)
        val effectiveRadius = radiusMeters + (accuracy?.coerceAtLeast(0f)?.toInt() ?: 0)
        val inside = distance <= effectiveRadius

        if (unusable) {
            // Near but unprovable is Uncertain; far and unprovable is simply still approaching.
            return previous.copy(
                state = if (inside) ArrivalState.Uncertain else ArrivalState.Approaching,
                consecutiveInside = 0,
                metresAway = metresAway
            )
        }

        if (!inside) {
            val leaving = distance > effectiveRadius + exitMarginMeters
            return previous.copy(
                state = ArrivalState.Approaching,
                consecutiveInside = if (leaving) 0 else previous.consecutiveInside,
                metresAway = metresAway
            )
        }

        val settled = when {
            !requireStationary -> true
            evidence.stationary == true -> true
            else -> false
        }
        val count = previous.consecutiveInside + 1
        return when {
            settled && count >= confirmations -> ArrivalAssessment(ArrivalState.Arrived, count, metresAway, now)
            // Inside and moving, or not yet confirmed often enough: honest about being close, not arrived.
            evidence.stationary == null && requireStationary -> ArrivalAssessment(ArrivalState.Uncertain, count, metresAway, previous.decidedAt)
            else -> ArrivalAssessment(ArrivalState.Approaching, count, metresAway, previous.decidedAt)
        }
    }

    companion object {
        /** Driving to a street address: a wider circle, since the car stops before the door. */
        val Driving = ArrivalPolicy(radiusMeters = 80, confirmations = 2)

        /** On foot: tighter, and a person on foot is often "stationary" only briefly. */
        val Walking = ArrivalPolicy(radiusMeters = 30, confirmations = 2, requireStationary = false)

        fun forMode(mode: TravelMode): ArrivalPolicy = when (mode) {
            TravelMode.Drive -> Driving
            TravelMode.Walk, TravelMode.Cycle -> Walking
        }
    }
}
