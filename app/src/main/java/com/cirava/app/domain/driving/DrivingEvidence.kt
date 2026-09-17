package com.cirava.app.domain.driving

import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/**
 * Neutral movement buckets. Not speeding, not a limit, not a law: a description of a
 * platform speed value against policy thresholds (docs/adr/0023).
 */
enum class MovementLevel {
    Stationary,
    Low,
    Sustained,
    Elevated
}

/**
 * INITIAL POLICY DEFAULTS — SUBJECT TO VALIDATION. Metres per second; every bound is a
 * constructor parameter so the buckets can be revised without touching the model.
 */
data class MovementPolicy(
    val stationaryBelow: Float = 0.5f,
    val lowBelow: Float = 3f,
    val elevatedFrom: Float = 8f
) {
    init {
        require(stationaryBelow > 0f && stationaryBelow < lowBelow && lowBelow < elevatedFrom)
    }

    fun classify(speedMps: Float): MovementLevel = when {
        speedMps < stationaryBelow -> MovementLevel.Stationary
        speedMps < lowBelow -> MovementLevel.Low
        speedMps < elevatedFrom -> MovementLevel.Sustained
        else -> MovementLevel.Elevated
    }

    companion object {
        val InitialDefaults = MovementPolicy()
    }
}

/**
 * One location sample, read as driving evidence at a moment in time. Everything the
 * truth model already knows about the sample is preserved: its age, whether the grant
 * was precise, whether it was mocked, and where it came from. A sample that is stale,
 * approximate or mocked is still evidence — of what Cirava cannot claim.
 */
data class DrivingEvidence(
    val capturedAt: Instant,
    val accuracyMode: LocationAccuracyMode,
    val mocked: Boolean,
    val source: LocationSource,
    val speedMps: Float?,
    val level: MovementLevel?
) {
    /** Precise, not mocked, and carrying a speed: what a sample must be to count in a run at all. */
    val usableAsHistory: Boolean
        get() = accuracyMode == LocationAccuracyMode.Precise && !mocked && level != null

    /** Freshness is a function of *now*, never stored: the same sample goes stale as the clock moves. */
    fun freshnessAt(now: Instant, policy: FreshnessPolicy): LocationFreshness =
        policy.classify(java.time.Duration.between(capturedAt, now).let { if (it.isNegative) java.time.Duration.ZERO else it }.toKotlinDuration())

    /** [usableAsHistory] and still Live at [now]: the only kind that may support a claim about *now*. */
    fun usableForCurrentState(now: Instant, policy: FreshnessPolicy): Boolean =
        usableAsHistory && freshnessAt(now, policy) == LocationFreshness.Live

    companion object {
        fun from(sample: LocationSample, movement: MovementPolicy): DrivingEvidence = DrivingEvidence(
            capturedAt = sample.capturedAt,
            accuracyMode = sample.accuracyMode,
            mocked = sample.mocked,
            source = sample.source,
            speedMps = sample.speedMps,
            level = sample.speedMps?.let(movement::classify)
        )
    }
}

/**
 * What Cirava is prepared to say. The names are the certainty: there is no
 * "confirmed" and no "guaranteed". [UserStarted] is a fact about intent, not about
 * movement — it is reported alongside whatever the evidence shows.
 */
enum class DrivingConfidence {
    Unknown,
    NotDriving,
    PossibleDriving,
    LikelyDriving,
    UserStarted
}

/** Why the policy said what it said. Rendered as plain sentences by the UI; logged as codes. */
enum class EvidenceReason {
    UserStartedSession,
    NoEvidence,
    StaleEvidence,
    MockedLocation,
    NoSpeedInSample,
    ApproximateLocation,
    Stationary,
    LowMovement,
    SustainedMovement,
    ElevatedTooBrief,
    ElevatedSustained
}

data class DrivingAssessment(
    val confidence: DrivingConfidence,
    val reasons: List<EvidenceReason>,
    /** How long the trailing run of usable Elevated evidence has lasted, when there is one. */
    val elevatedFor: Duration = Duration.ZERO,
    val latest: DrivingEvidence? = null
)

/**
 * The deterministic, explainable read of a window of evidence (docs/adr/0023).
 *
 * Rules, in order: no evidence → Unknown. The latest sample decides what can be
 * claimed *now*: mocked → Unknown; not Live → Unknown; no speed → Unknown;
 * approximate → at most PossibleDriving (Sustained/Elevated) or Unknown; precise and
 * fresh → Stationary/Low = NotDriving, Sustained = PossibleDriving, Elevated =
 * PossibleDriving until a run of usable Elevated samples, none more than [maxGap]
 * apart, has lasted [likelyAfter] — then LikelyDriving. A user-started session is
 * reported as UserStarted with the evidence reasons attached, never upgraded by them.
 *
 * INITIAL POLICY DEFAULTS — SUBJECT TO VALIDATION.
 */
data class DrivingEvidencePolicy(
    val freshness: FreshnessPolicy = FreshnessPolicy.InitialDefaults,
    val likelyAfter: Duration = Duration.ofSeconds(60),
    val maxGap: Duration = Duration.ofSeconds(20)
) {
    init {
        require(!likelyAfter.isNegative && !maxGap.isNegative)
    }

    fun assess(session: DrivingSession?, window: List<DrivingEvidence>, now: Instant): DrivingAssessment {
        val passive = assessPassive(window, now)
        return if (session != null && session.state == DrivingSessionState.Active && session.startMode == DrivingStartMode.UserStarted) {
            passive.copy(confidence = DrivingConfidence.UserStarted, reasons = listOf(EvidenceReason.UserStartedSession) + passive.reasons)
        } else passive
    }

    private fun assessPassive(window: List<DrivingEvidence>, now: Instant): DrivingAssessment {
        val sorted = window.sortedBy { it.capturedAt }
        val latest = sorted.lastOrNull() ?: return DrivingAssessment(DrivingConfidence.Unknown, listOf(EvidenceReason.NoEvidence))
        if (latest.mocked) return DrivingAssessment(DrivingConfidence.Unknown, listOf(EvidenceReason.MockedLocation), latest = latest)
        if (latest.freshnessAt(now, freshness) != LocationFreshness.Live) return DrivingAssessment(DrivingConfidence.Unknown, listOf(EvidenceReason.StaleEvidence), latest = latest)
        val level = latest.level ?: return DrivingAssessment(DrivingConfidence.Unknown, listOf(EvidenceReason.NoSpeedInSample), latest = latest)
        if (latest.accuracyMode != LocationAccuracyMode.Precise) {
            return when (level) {
                MovementLevel.Sustained, MovementLevel.Elevated ->
                    DrivingAssessment(DrivingConfidence.PossibleDriving, listOf(EvidenceReason.ApproximateLocation, reasonFor(level)), latest = latest)
                MovementLevel.Stationary, MovementLevel.Low ->
                    DrivingAssessment(DrivingConfidence.Unknown, listOf(EvidenceReason.ApproximateLocation, reasonFor(level)), latest = latest)
            }
        }
        return when (level) {
            MovementLevel.Stationary, MovementLevel.Low -> DrivingAssessment(DrivingConfidence.NotDriving, listOf(reasonFor(level)), latest = latest)
            MovementLevel.Sustained -> DrivingAssessment(DrivingConfidence.PossibleDriving, listOf(EvidenceReason.SustainedMovement), latest = latest)
            MovementLevel.Elevated -> {
                val run = trailingElevatedRun(sorted)
                if (run >= likelyAfter) DrivingAssessment(DrivingConfidence.LikelyDriving, listOf(EvidenceReason.ElevatedSustained), run, latest)
                else DrivingAssessment(DrivingConfidence.PossibleDriving, listOf(EvidenceReason.ElevatedTooBrief), run, latest)
            }
        }
    }

    /** Span of the trailing run of usable Elevated samples with no gap over [maxGap]. */
    private fun trailingElevatedRun(sorted: List<DrivingEvidence>): Duration {
        var end = sorted.size - 1
        var start = end
        while (start - 1 >= 0) {
            val previous = sorted[start - 1]
            val current = sorted[start]
            // Earlier samples were fresh when they arrived; the run is bounded by maxGap, and it ends at a Live sample.
            val qualifies = previous.usableAsHistory && previous.level == MovementLevel.Elevated &&
                Duration.between(previous.capturedAt, current.capturedAt) <= maxGap
            if (!qualifies) break
            start -= 1
        }
        return Duration.between(sorted[start].capturedAt, sorted[end].capturedAt)
    }

    private fun reasonFor(level: MovementLevel): EvidenceReason = when (level) {
        MovementLevel.Stationary -> EvidenceReason.Stationary
        MovementLevel.Low -> EvidenceReason.LowMovement
        MovementLevel.Sustained -> EvidenceReason.SustainedMovement
        MovementLevel.Elevated -> EvidenceReason.ElevatedTooBrief
    }

    companion object {
        val InitialDefaults = DrivingEvidencePolicy()
    }
}
