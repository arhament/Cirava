package com.cirava.app.domain.location

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How old a location reading is, independent of whether it is available at all.
 *
 * Orthogonal to [LocationAvailability] by design, so that combinations like
 * `Available` + `Stale` or `Offline(lastKnown)` + `Aging` are representable. Cirava's
 * core promise is that it never presents a position as fresher than it is, which
 * requires freshness to be a value the UI can read — not an assumption it makes.
 */
sealed interface LocationFreshness {
    data object Live : LocationFreshness
    data object Recent : LocationFreshness
    data object Aging : LocationFreshness
    data object Stale : LocationFreshness
}

/**
 * Thresholds for classifying a reading's age.
 *
 * ## These are INITIAL POLICY DEFAULTS, not product constants.
 *
 * Nothing here has been validated against real-world behaviour yet. They are starting
 * points chosen to be defensible, not measurements. Real update cadence depends on the
 * sampling policy, OEM background restrictions, doze, and connectivity. The Phase 5
 * engine records the evidence needed ([LocationTelemetry]: inter-update intervals and
 * capture-to-receive latency, never coordinates); these numbers change only once that
 * evidence has been read across real conditions.
 *
 * TODO(telemetry): re-derive once LocationTelemetry has been read on real devices.
 * Specifically measure the real distribution of inter-update intervals per device state
 * (moving/stationary, charging/battery, foreground/background) and re-derive these
 * boundaries from it. Until then, treat any user-visible wording tied to these numbers
 * as provisional, and do not encode them into copy, marketing, or tests as guarantees.
 *
 * Thresholds are a parameter rather than a hardcoded constant precisely so that
 * re-deriving them later is a configuration change, not a refactor.
 */
data class FreshnessPolicy(
    val liveWithin: Duration = 30.seconds,
    val recentWithin: Duration = 5.minutes,
    val agingWithin: Duration = 30.minutes
) {
    init {
        require(liveWithin < recentWithin && recentWithin < agingWithin) {
            "Freshness thresholds must increase: live < recent < aging"
        }
    }

    /**
     * Classifies an age. Takes the age directly rather than a clock so this stays a
     * pure function — testable at its boundaries with no time source to fake.
     */
    fun classify(age: Duration): LocationFreshness = when {
        age <= liveWithin -> LocationFreshness.Live
        age <= recentWithin -> LocationFreshness.Recent
        age <= agingWithin -> LocationFreshness.Aging
        else -> LocationFreshness.Stale
    }

    companion object {
        /** The unvalidated starting policy. See the class documentation before relying on it. */
        val InitialDefaults = FreshnessPolicy()
    }
}
