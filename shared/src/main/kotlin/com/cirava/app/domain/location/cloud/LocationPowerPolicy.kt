package com.cirava.app.domain.location.cloud

import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingPolicy
import com.cirava.app.domain.location.SamplingQuality
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What to ask the platform for while sharing continuously (docs/adr/0041): the
 * accuracy/cadence trade-off follows how the person is moving and what the battery
 * can afford, so a phone on a desk is not asking the GPS for a fix every five seconds
 * for hours. A safety session is the one situation that is never slowed down.
 *
 * Foreground use keeps the Phase 5 [SamplingPolicy]; this policy only plans
 * [CollectionMode.ContinuousSharing].
 *
 * No plan asks the platform to drop fixes by distance (2026-11-29). With a 25 m floor a phone on a desk received no
 * fix at all, so nothing was sent and the people watching saw a sharer "Stale" after 30 minutes (the owner's Xiaomi,
 * 66 minutes without an upload, its foreground service running); and because movement is classified from fixes, a
 * person who stopped walking or parked stayed on the walking or driving plan, GPS included, for as long as they stood
 * still. Fixes keep coming; [RemoteLocationUploadPolicy] decides which are worth sending (a still phone: one every
 * [RemoteLocationUploadPolicy.maxStaleness]).
 *
 * ## INITIAL DEFAULTS, unvalidated. The Xiaomi benchmark and telemetry revise them.
 */
data class LocationPowerPolicy(
    val stationary: SamplingPlan = SamplingPlan(SamplingQuality.BalancedPower, 2.minutes, 60.seconds, 60.seconds),
    val walking: SamplingPlan = SamplingPlan(SamplingQuality.BalancedPower, 15.seconds, 5.seconds, 10.seconds),
    val driving: SamplingPlan = SamplingPlan(SamplingQuality.HighAccuracy, 5.seconds, 2.seconds, Duration.ZERO),
    val safety: SamplingPlan = SamplingPlan(SamplingQuality.HighAccuracy, 5.seconds, 2.seconds, Duration.ZERO),
    val approximate: SamplingPlan = SamplingPlan(SamplingQuality.LowPower, 60.seconds, 30.seconds, 30.seconds),
    val powerSaveStretch: Int = 2,
    val lowBatteryStretch: Int = 2,
    val criticalBatteryStretch: Int = 3,
    val foreground: SamplingPolicy = SamplingPolicy.InitialDefaults
) {
    init { require(powerSaveStretch >= 1 && lowBatteryStretch >= 1 && criticalBatteryStretch >= 1) }

    /** `null` means: register nothing. */
    fun plan(mode: CollectionMode, accuracyMode: LocationAccuracyMode, movement: MovementClass, situation: UploadSituation): SamplingPlan? {
        if (mode != CollectionMode.ContinuousSharing) return foreground.plan(mode, accuracyMode, situation.powerSaveMode)
        if (situation.safetyActive) return safety
        val base = when {
            accuracyMode != LocationAccuracyMode.Precise -> approximate
            situation.drivingActive || movement == MovementClass.Driving -> driving
            movement == MovementClass.Walking -> walking
            else -> stationary
        }
        var stretch = 1
        if (situation.powerSaveMode) stretch *= powerSaveStretch
        when (situation.battery) {
            BatteryBand.Low -> stretch *= lowBatteryStretch
            BatteryBand.Critical -> stretch *= criticalBatteryStretch
            else -> Unit
        }
        if (stretch == 1) return base
        // A stretched plan never asks for high accuracy: the battery is the point.
        val quality = if (base.quality == SamplingQuality.HighAccuracy) SamplingQuality.BalancedPower else base.quality
        return base.copy(quality = quality, interval = base.interval * stretch, minInterval = base.minInterval * stretch, maxDelay = base.maxDelay * stretch)
    }

    companion object {
        val InitialDefaults = LocationPowerPolicy()
    }
}
