package com.cirava.app.features.location

import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationCaveat
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationTruth
import com.cirava.app.domain.location.PermissionNeed
import java.time.Instant
import kotlin.time.Duration

/**
 * Words for every location truth. The rule for all of them: the copy claims exactly
 * what the engine knows. "Live" is a classification the policy produced, never a
 * rounding-up; a last-known position is always labelled as such; an approximate
 * position is never described as a place.
 */
object LocationCopy {

    /** Age as a person reads it. Never "just now": seconds are seconds. */
    fun age(age: Duration): String {
        val s = age.inWholeSeconds
        return when {
            s < 60 -> "${s}s ago"
            s < 3600 -> "${s / 60} min ago"
            s < 86_400 -> "${s / 3600}h ${(s % 3600) / 60}m ago"
            else -> "${s / 86_400}d ago"
        }
    }

    fun accuracyMode(mode: LocationAccuracyMode): String = when (mode) {
        LocationAccuracyMode.Precise -> "Precise location"
        LocationAccuracyMode.Approximate -> "Approximate location"
        LocationAccuracyMode.Unknown -> "Location"
    }


    fun source(source: LocationSource): String = when (source) {
        LocationSource.Gnss -> "Satellite"
        LocationSource.Network -> "Network"
        LocationSource.Passive -> "Passive"
        LocationSource.GeofenceTransition -> "Place boundary"
        LocationSource.ManualCheckIn -> "Check-in"
        LocationSource.Unknown -> "Source not reported"
    }

    fun caveat(caveat: LocationCaveat): String = when (caveat) {
        LocationCaveat.BackgroundRestricted -> "Android is restricting Cirava in the background. Location only updates while the app is open."
        LocationCaveat.PowerSaveMode -> "Battery saver is on. Updates arrive less often."
        LocationCaveat.MockedLocation -> "This position comes from a test/mock provider, not a real fix."
        LocationCaveat.ClockSkewSuspected -> "This phone's clock disagrees with its own timer. Ages shown may be off."
    }

    /** Turns a truth into what a surface renders. Pure; the age is computed against [now]. */
    fun present(truth: LocationTruth, now: Instant): LocationPresentationModel {
        val caveats = truth.caveats.map(::caveat)
        fun lastKnownBlock(sample: LocationSample?, freshness: LocationFreshness?, headline: String, detail: String, remediation: LocationRemediation?, collecting: Boolean) =
            LocationPresentationModel(
                headline = headline,
                detail = if (sample == null) detail else "$detail Last known position shown below — ${age(sample.age(now))}.",
                remediation = remediation,
                coordinate = sample?.coordinate,
                accuracyRadiusMeters = sample?.accuracyMeters,
                accuracyMode = sample?.accuracyMode,
                freshness = freshness,
                ageLabel = sample?.let { age(it.age(now)) },
                capturedAt = sample?.capturedAt,
                source = sample?.source,
                isLastKnown = sample != null,
                isCollecting = collecting,
                caveats = caveats
            )

        return when (truth) {
            is LocationTruth.PermissionRequired -> LocationPresentationModel(
                headline = when (truth.need) {
                    PermissionNeed.CanAsk -> "Cirava doesn't have location access"
                    PermissionNeed.DeniedPermanently -> "Location access is off for Cirava"
                },
                detail = when (truth.need) {
                    PermissionNeed.CanAsk -> "Nothing is collected until you allow it. Location stays on this phone; being in a circle never shares it."
                    PermissionNeed.DeniedPermanently -> "Android is no longer asking. Turn it on in app settings if you want Cirava to see where this phone is."
                },
                remediation = when (truth.need) {
                    PermissionNeed.CanAsk -> LocationRemediation.RequestPermission
                    PermissionNeed.DeniedPermanently -> LocationRemediation.OpenAppSettings
                },
                coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null,
                ageLabel = null, capturedAt = null, source = null, isLastKnown = false, isCollecting = false,
                caveats = caveats
            )
            is LocationTruth.ServicesDisabled -> LocationPresentationModel(
                headline = "Location is turned off on this phone",
                detail = "Cirava can't get a position until the phone's location setting is on. This isn't about Cirava's permission.",
                remediation = LocationRemediation.OpenLocationSettings,
                coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null,
                ageLabel = null, capturedAt = null, source = null, isLastKnown = false, isCollecting = false,
                caveats = caveats
            )
            is LocationTruth.Idle -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = "Not collecting location",
                detail = "Nothing is being tracked. Start to see what Cirava would know.",
                remediation = LocationRemediation.StartCollecting,
                collecting = false
            )
            is LocationTruth.Acquiring -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = "Getting a fix…",
                detail = "No position from this session yet.",
                remediation = LocationRemediation.StopCollecting,
                collecting = true
            )
            is LocationTruth.ProviderUnavailable -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = "The location provider is unavailable",
                detail = "Android reports its provider is disabled right now.",
                remediation = LocationRemediation.StopCollecting,
                collecting = true
            )
            is LocationTruth.Failed -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = "Location stopped unexpectedly",
                detail = "The platform reported ${truth.cause}.",
                remediation = LocationRemediation.StartCollecting,
                collecting = false
            )
            is LocationTruth.Positioned -> {
                val s = truth.sample
                LocationPresentationModel(
                    headline = if (truth.isLastKnown) "Last known position" else accuracyMode(s.accuracyMode),
                    // Accuracy is carried as a number (rendered by AccuracyIndicator), not repeated here.
                    detail = listOfNotNull(
                        if (truth.isLastKnown) "Not from this session" else null,
                        source(s.source)
                    ).joinToString(" · "),
                    remediation = LocationRemediation.StopCollecting,
                    coordinate = s.coordinate,
                    accuracyRadiusMeters = s.accuracyMeters,
                    accuracyMode = s.accuracyMode,
                    freshness = truth.freshness,
                    ageLabel = age(s.age(now)),
                    capturedAt = s.capturedAt,
                    source = s.source,
                    isLastKnown = truth.isLastKnown,
                    isCollecting = true,
                    caveats = caveats
                )
            }
        }
    }

    fun remediation(remediation: LocationRemediation): String = when (remediation) {
        LocationRemediation.RequestPermission -> "Allow location access"
        LocationRemediation.OpenAppSettings -> "Open app settings"
        LocationRemediation.OpenLocationSettings -> "Open location settings"
        LocationRemediation.StartCollecting -> "Start"
        LocationRemediation.StopCollecting -> "Stop"
    }
}
