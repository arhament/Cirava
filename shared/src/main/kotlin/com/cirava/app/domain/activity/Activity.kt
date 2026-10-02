package com.cirava.app.domain.activity

import com.cirava.app.domain.driving.DrivingEvidence
import com.cirava.app.domain.driving.EvidenceReason
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import java.time.Duration
import java.time.Instant

/**
 * What somebody's phone says they are doing, derived automatically (docs/adr/0046).
 *
 * **Not a trip.** A trip is a declared intent with a destination, a route, an ETA and an arrival. An
 * activity is a reading about movement, and a person can drive with no trip or have a trip while
 * walking. Nothing here plans a route or knows what a destination is.
 *
 * **Not a replacement for the driving model.** Phase 9's [com.cirava.app.domain.driving.DrivingConfidence]
 * answers "may Cirava say this person is driving", with a vocabulary built for one question and one
 * audience: the person themselves, looking at their own screen. This answers a different question —
 * "which of five things is happening" — for a circle member looking at a map. They coexist, and the
 * audit's finding is why: `DrivingEvidencePolicy` already classifies passively, so this extends its
 * taxonomy rather than duplicating its logic.
 */
enum class ActivityKind {
    /** Not moving, as far as consecutive usable samples can tell. */
    Stationary,

    Walking,

    /**
     * On a bicycle. Never reported at [ActivityCertainty.High] — see [ActivityPolicy]. The band
     * overlaps a fast walk at the bottom and congested traffic at the top, and speed alone cannot
     * separate them.
     */
    Cycling,

    Driving,

    /**
     * Cirava does not know. Distinct from [Stationary], which is a claim that somebody is still, and
     * distinct from "not shared", which is a fact about consent and is not an activity at all.
     */
    Unknown
}

/**
 * How much the evidence supports the reading. Three values, because a fourth would invite a precision
 * the inputs do not have.
 *
 * [High] means a run of fresh, precise, unmocked samples agree. [Medium] means they agree but the band
 * is ambiguous, or the run is short. [Low] means one sample, or degraded evidence.
 */
enum class ActivityCertainty { Low, Medium, High }

/**
 * One reading, and why. [reasons] reuses [EvidenceReason] rather than inventing a parallel vocabulary:
 * the reasons a classifier can give are the same whichever question it is answering, and the driving
 * screen already renders them as sentences.
 */
data class ActivityReading(
    val kind: ActivityKind,
    val certainty: ActivityCertainty,
    val observedAt: Instant,
    val reasons: List<EvidenceReason> = emptyList(),
    /** Kept for the UI's "about 50 km/h" line. Never a position, and never a trace. */
    val speedMps: Float? = null
) {
    init {
        require(kind != ActivityKind.Unknown || certainty == ActivityCertainty.Low) {
            "Unknown is never more than Low certainty: it is the absence of a claim"
        }
        require(kind != ActivityKind.Cycling || certainty != ActivityCertainty.High) {
            "Cycling cannot be High: the band overlaps a fast walk and slow traffic (docs/adr/0046)"
        }
    }

    /** True when this reading says nothing. Callers show "not available", never "stationary". */
    val isUnknown: Boolean get() = kind == ActivityKind.Unknown

    companion object {
        fun unknown(at: Instant, reasons: List<EvidenceReason> = emptyList()) =
            ActivityReading(ActivityKind.Unknown, ActivityCertainty.Low, at, reasons)
    }
}

/**
 * A change worth telling somebody about. Produced only by [ActivityPolicy.advance] when a candidate
 * has actually displaced the current reading — never once per sample.
 */
data class ActivityTransition(val from: ActivityKind, val to: ActivityKind, val at: Instant) {
    init {
        require(from != to) { "a transition changes something" }
    }
}

/**
 * The state [ActivityPolicy] carries between samples. Opaque to callers: they hold it and hand it back.
 *
 * It exists because hysteresis cannot be a function of one sample. The current reading, the candidate
 * trying to replace it, and when that candidate first appeared are all needed, and keeping them here
 * rather than in a service means the whole rule is testable with no clock and no device.
 */
data class ActivityState(
    val current: ActivityReading,
    val candidate: ActivityKind? = null,
    val candidateSince: Instant? = null,
    val lastSampleAt: Instant? = null
) {
    init {
        require((candidate == null) == (candidateSince == null)) { "a candidate has a start time" }
    }

    companion object {
        fun start(at: Instant) = ActivityState(ActivityReading.unknown(at))
    }
}

/**
 * The deterministic read of movement into an activity, with hysteresis.
 *
 * ## INITIAL POLICY DEFAULTS — SUBJECT TO VALIDATION
 *
 * The bands are metres per second and every bound is a constructor parameter, following
 * [com.cirava.app.domain.driving.MovementPolicy]: these are defensible starting points, not
 * measurements, and re-deriving them from real device telemetry must be a configuration change rather
 * than a refactor.
 *
 * ## Why hysteresis is in the model and not in the UI
 *
 * Phase 9 debounced exactly one thing — the elevated run that promotes `PossibleDriving` to
 * `LikelyDriving`. Five states can flap where one promotion could not, and a few noisy GPS samples
 * must not produce "Driving, Walking, Driving, Cycling, Driving". Debouncing in a composable would be
 * a display trick that the server, the facts and the tests would all disagree with. Here it is the
 * rule, so everything reads the same answer.
 *
 * A candidate kind must hold for [dwell] before it displaces the current one. A gap longer than
 * [maxGap] between samples invalidates the run and yields [ActivityKind.Unknown] — because a gap is
 * the absence of evidence, and the honest answer to "what are they doing" after two silent minutes is
 * "I don't know", not the last thing seen.
 */
data class ActivityPolicy(
    val stationaryBelow: Float = 0.5f,
    val walkingBelow: Float = 2.5f,
    val cyclingBelow: Float = 7.0f,
    val dwell: Duration = Duration.ofSeconds(45),
    val maxGap: Duration = Duration.ofSeconds(90),
    val freshness: FreshnessPolicy = FreshnessPolicy(),
    /** A run at least this long, with no gap over [maxGap], is what [ActivityCertainty.High] means. */
    val confidentAfter: Duration = Duration.ofSeconds(90)
) {
    init {
        require(stationaryBelow > 0f && stationaryBelow < walkingBelow && walkingBelow < cyclingBelow) {
            "activity bands must increase: stationary < walking < cycling"
        }
        require(!dwell.isNegative && !maxGap.isZero && !maxGap.isNegative) { "dwell and maxGap are positive" }
        require(dwell <= maxGap) { "a candidate that cannot outlive a gap can never be promoted" }
    }

    /**
     * One sample read as a candidate kind, with the reasons it could not say more.
     *
     * Degraded evidence yields [ActivityKind.Unknown] rather than a guess, and the distinction is
     * deliberate: an approximate fix tells you roughly *where* somebody is and nothing reliable about
     * how fast, a mocked location is not evidence of anything, and a sample with no speed is a
     * position, not a movement.
     */
    fun candidateOf(evidence: DrivingEvidence, now: Instant): Pair<ActivityKind, List<EvidenceReason>> {
        if (evidence.mocked) return ActivityKind.Unknown to listOf(EvidenceReason.MockedLocation)
        if (evidence.speedMps == null) return ActivityKind.Unknown to listOf(EvidenceReason.NoSpeedInSample)
        if (evidence.accuracyMode != LocationAccuracyMode.Precise) {
            return ActivityKind.Unknown to listOf(EvidenceReason.ApproximateLocation)
        }
        if (evidence.freshnessAt(now, freshness) != LocationFreshness.Live) {
            return ActivityKind.Unknown to listOf(EvidenceReason.StaleEvidence)
        }
        val kind = kindOf(evidence.speedMps)
        return kind to listOf(reasonFor(kind, evidence.level))
    }

    /** The band a speed falls in. Pure, so the boundaries are testable without a sample. */
    fun kindOf(speedMps: Float): ActivityKind = when {
        speedMps < stationaryBelow -> ActivityKind.Stationary
        speedMps < walkingBelow -> ActivityKind.Walking
        speedMps < cyclingBelow -> ActivityKind.Cycling
        else -> ActivityKind.Driving
    }

    /**
     * Applies one sample to [state] and returns the new state plus any transition it caused.
     *
     * The order matters. A gap is checked first, because a sample arriving after silence says nothing
     * about the silence. Then an agreeing sample extends the current run. Then a disagreeing one opens
     * or extends a candidacy, and only a candidacy older than [dwell] displaces anything.
     */
    fun advance(state: ActivityState, evidence: DrivingEvidence, now: Instant): Advance {
        val (candidate, reasons) = candidateOf(evidence, now)
        val gapped = state.lastSampleAt?.let { Duration.between(it, now) > maxGap } ?: false

        // A gap drops the claim rather than carrying it forward. Nothing is transitioned *to*
        // Unknown-as-an-event: a circle member sees the reading stop being current, which is what
        // "I don't know" looks like, and no fact is produced for an absence of evidence.
        if (gapped) {
            val reset = ActivityState(
                current = ActivityReading.unknown(now, listOf(EvidenceReason.StaleEvidence)),
                candidate = candidate.takeIf { it != ActivityKind.Unknown },
                candidateSince = now.takeIf { candidate != ActivityKind.Unknown },
                lastSampleAt = now
            )
            return Advance(reset, transition = null)
        }

        if (candidate == ActivityKind.Unknown) {
            // One bad sample does not erase a good run; it just fails to extend it. The run's own age
            // still governs certainty, so a degraded sample quietly costs confidence over time.
            return Advance(state.copy(candidate = null, candidateSince = null, lastSampleAt = now), transition = null)
        }

        if (candidate == state.current.kind) {
            val runSince = state.current.observedAt
            val held = Duration.between(runSince, now)
            val promoted = state.current.copy(
                certainty = certaintyFor(candidate, held),
                reasons = reasons,
                speedMps = evidence.speedMps
            )
            return Advance(state.copy(current = promoted, candidate = null, candidateSince = null, lastSampleAt = now), transition = null)
        }

        val since = if (state.candidate == candidate) state.candidateSince!! else now
        val held = Duration.between(since, now)
        if (held < dwell) {
            return Advance(state.copy(candidate = candidate, candidateSince = since, lastSampleAt = now), transition = null)
        }

        // The candidate has outlasted the dwell: it becomes current, dated from when it first appeared
        // rather than from now, so its run length — and therefore its certainty — is honest.
        val reading = ActivityReading(
            kind = candidate,
            certainty = certaintyFor(candidate, held),
            observedAt = since,
            reasons = reasons,
            speedMps = evidence.speedMps
        )
        val transition = if (state.current.kind == candidate) null else ActivityTransition(state.current.kind, candidate, now)
        return Advance(ActivityState(reading, null, null, now), transition)
    }

    /**
     * Certainty from the length of the agreeing run, capped by what the band can honestly support.
     *
     * Cycling's cap is the recorded cost of not taking `ACTIVITY_RECOGNITION`: a fast walk is about
     * 2 m/s and a slow bicycle about 3, and congested traffic sits in the same band from above.
     */
    fun certaintyFor(kind: ActivityKind, heldFor: Duration): ActivityCertainty {
        if (kind == ActivityKind.Unknown) return ActivityCertainty.Low
        val base = when {
            heldFor >= confidentAfter -> ActivityCertainty.High
            heldFor >= dwell -> ActivityCertainty.Medium
            else -> ActivityCertainty.Low
        }
        return if (kind == ActivityKind.Cycling && base == ActivityCertainty.High) ActivityCertainty.Medium else base
    }

    /** The reason code for a band, so the UI can say why without this file knowing any copy. */
    private fun reasonFor(kind: ActivityKind, level: MovementLevel?): EvidenceReason = when (kind) {
        ActivityKind.Stationary -> EvidenceReason.Stationary
        ActivityKind.Walking -> EvidenceReason.LowMovement
        ActivityKind.Cycling -> EvidenceReason.SustainedMovement
        ActivityKind.Driving -> if (level == MovementLevel.Elevated) EvidenceReason.ElevatedSustained else EvidenceReason.SustainedMovement
        ActivityKind.Unknown -> EvidenceReason.NoEvidence
    }

    /** The outcome of one sample: the state to keep, and the transition to publish if there was one. */
    data class Advance(val state: ActivityState, val transition: ActivityTransition?)

    companion object {
        val InitialDefaults = ActivityPolicy()
    }
}
