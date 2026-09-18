package com.cirava.app.domain.location

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The accuracy/power trade-off requested from the platform. Maps onto Android's request quality. */
enum class SamplingQuality {
    HighAccuracy,
    BalancedPower,
    LowPower
}

/**
 * What the engine asks the platform for. [interval] is the desired cadence,
 * [minInterval] the fastest the engine will accept, [maxDelay] how long the platform
 * may batch deliveries (zero means deliver as they arrive).
 */
data class SamplingPlan(
    val quality: SamplingQuality,
    val interval: Duration,
    val minInterval: Duration,
    val maxDelay: Duration
) {
    init {
        require(interval > Duration.ZERO) { "interval must be positive" }
        require(minInterval >= Duration.ZERO && minInterval <= interval) { "minInterval must be within [0, interval]" }
        require(maxDelay >= Duration.ZERO) { "maxDelay cannot be negative" }
    }
}

/**
 * Turns a [CollectionMode] and the device's situation into a [SamplingPlan].
 *
 * ## These are INITIAL POLICY DEFAULTS — SUBJECT TO TELEMETRY VALIDATION.
 *
 * Nothing here has been measured. The plans are conservative starting points: the
 * engine never asks for high accuracy by default, approximate permission gets a lower
 * cadence because the platform already throttles coarse updates heavily, and power
 * saver stretches every interval. [LocationTelemetry] exists so the next revision of
 * this table is derived from real inter-update intervals rather than chosen.
 *
 * No battery percentage is promised anywhere. Inputs are deliberately few — mode,
 * accuracy mode, power-save — because a policy with inputs nobody has measured is
 * complexity without evidence.
 */
data class SamplingPolicy(
    val foregroundPrecise: SamplingPlan = SamplingPlan(SamplingQuality.BalancedPower, 5.seconds, 2.seconds, Duration.ZERO),
    val foregroundApproximate: SamplingPlan = SamplingPlan(SamplingQuality.LowPower, 30.seconds, 15.seconds, Duration.ZERO),
    val powerSaveStretch: Int = 2
) {
    init {
        require(powerSaveStretch >= 1) { "powerSaveStretch must be at least 1" }
    }

    /** `null` means: register nothing. [CollectionMode.Idle] never produces a plan. */
    fun plan(mode: CollectionMode, accuracyMode: LocationAccuracyMode, powerSaveMode: Boolean): SamplingPlan? {
        val base = when (mode) {
            CollectionMode.Idle -> return null
            CollectionMode.ForegroundUse -> when (accuracyMode) {
                LocationAccuracyMode.Precise -> foregroundPrecise
                // Unknown is treated as approximate: when in doubt, ask for less.
                LocationAccuracyMode.Approximate, LocationAccuracyMode.Unknown -> foregroundApproximate
            }
        }
        return if (powerSaveMode) base.copy(
            interval = base.interval * powerSaveStretch,
            minInterval = base.minInterval * powerSaveStretch
        ) else base
    }

    companion object {
        /** The unmeasured starting policy. See the class documentation before relying on it. */
        val InitialDefaults = SamplingPolicy()
    }
}
