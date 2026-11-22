package com.cirava.app.features.location

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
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
    fun age(age: Duration): UiText {
        val s = age.inWholeSeconds
        return when {
            s < 60 -> plural(R.plurals.location_copy_age_seconds, s.toInt(), s)
            s < 3600 -> plural(R.plurals.location_copy_age_minutes, (s / 60).toInt(), s / 60)
            s < 86_400 -> res(R.string.location_copy_age_hours_minutes, s / 3600, (s % 3600) / 60)
            else -> plural(R.plurals.location_copy_age_days, (s / 86_400).toInt(), s / 86_400)
        }
    }

    fun accuracyMode(mode: LocationAccuracyMode): UiText = when (mode) {
        LocationAccuracyMode.Precise -> res(R.string.location_copy_accuracy_mode_precise)
        LocationAccuracyMode.Approximate -> res(R.string.location_copy_accuracy_mode_approximate)
        LocationAccuracyMode.Unknown -> res(R.string.location_copy_accuracy_mode_unknown)
    }


    fun source(source: LocationSource): UiText = when (source) {
        LocationSource.Gnss -> res(R.string.location_copy_source_gnss)
        LocationSource.Network -> res(R.string.location_copy_source_network)
        LocationSource.Passive -> res(R.string.location_copy_source_passive)
        LocationSource.GeofenceTransition -> res(R.string.location_copy_source_geofence_transition)
        LocationSource.ManualCheckIn -> res(R.string.location_copy_source_manual_check_in)
        LocationSource.Unknown -> res(R.string.location_copy_source_unknown)
    }

    fun caveat(caveat: LocationCaveat): UiText = when (caveat) {
        LocationCaveat.BackgroundRestricted -> res(R.string.location_copy_caveat_background_restricted)
        LocationCaveat.PowerSaveMode -> res(R.string.location_copy_caveat_power_save_mode)
        LocationCaveat.MockedLocation -> res(R.string.location_copy_caveat_mocked_location)
        LocationCaveat.ClockSkewSuspected -> res(R.string.location_copy_caveat_clock_skew_suspected)
    }

    /** Turns a truth into what a surface renders. Pure; the age is computed against [now]. */
    fun present(truth: LocationTruth, now: Instant): LocationPresentationModel {
        val caveats = truth.caveats.map(::caveat)
        fun lastKnownBlock(sample: LocationSample?, freshness: LocationFreshness?, headline: UiText, detail: UiText, remediation: LocationRemediation?, collecting: Boolean) =
            LocationPresentationModel(
                headline = headline,
                detail = if (sample == null) detail else res(R.string.location_copy_last_known_block_last_known_position_shown_below, detail, age(sample.age(now))),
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
                    PermissionNeed.CanAsk -> res(R.string.location_copy_last_known_block_can_ask)
                    PermissionNeed.DeniedPermanently -> res(R.string.location_copy_last_known_block_denied_permanently)
                },
                detail = when (truth.need) {
                    PermissionNeed.CanAsk -> res(R.string.location_copy_last_known_block_can_ask_2)
                    PermissionNeed.DeniedPermanently -> res(R.string.location_copy_last_known_block_denied_permanently_2)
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
                headline = res(R.string.location_copy_last_known_block_location_is_turned_off_on),
                detail = res(R.string.location_copy_last_known_block_cirava_can_t_get_a),
                remediation = LocationRemediation.OpenLocationSettings,
                coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null,
                ageLabel = null, capturedAt = null, source = null, isLastKnown = false, isCollecting = false,
                caveats = caveats
            )
            is LocationTruth.Idle -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = res(R.string.location_copy_last_known_block_not_collecting_location),
                detail = res(R.string.location_copy_last_known_block_nothing_is_being_tracked_start),
                remediation = LocationRemediation.StartCollecting,
                collecting = false
            )
            is LocationTruth.Acquiring -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = res(R.string.location_copy_last_known_block_getting_a_fix),
                detail = res(R.string.location_copy_last_known_block_no_position_from_this_session),
                remediation = LocationRemediation.StopCollecting,
                collecting = true
            )
            is LocationTruth.ProviderUnavailable -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = res(R.string.location_copy_last_known_block_the_location_provider_is_unavailable),
                detail = res(R.string.location_copy_last_known_block_android_reports_its_provider_is),
                remediation = LocationRemediation.StopCollecting,
                collecting = true
            )
            is LocationTruth.Failed -> lastKnownBlock(
                truth.lastKnown, truth.lastKnownFreshness,
                headline = res(R.string.location_copy_last_known_block_location_stopped_unexpectedly),
                detail = res(R.string.location_copy_last_known_block_the_platform_reported, truth.cause.toString()),
                remediation = LocationRemediation.StartCollecting,
                collecting = false
            )
            is LocationTruth.Positioned -> {
                val s = truth.sample
                LocationPresentationModel(
                    headline = if (truth.isLastKnown) res(R.string.location_copy_s_last_known_position) else accuracyMode(s.accuracyMode),
                    // Accuracy is carried as a number (rendered by AccuracyIndicator), not repeated here.
                    detail = UiText.Join(listOfNotNull(
                        if (truth.isLastKnown) res(R.string.location_copy_s_not_from_this_session) else null,
                        source(s.source)
                    ), R.string.list_separator_dot),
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

    fun remediation(remediation: LocationRemediation): UiText = when (remediation) {
        LocationRemediation.RequestPermission -> res(R.string.location_copy_remediation_request_permission)
        LocationRemediation.OpenAppSettings -> res(R.string.location_copy_remediation_open_app_settings)
        LocationRemediation.OpenLocationSettings -> res(R.string.location_copy_remediation_open_location_settings)
        LocationRemediation.StartCollecting -> res(R.string.location_copy_remediation_start_collecting)
        LocationRemediation.StopCollecting -> res(R.string.location_copy_remediation_stop_collecting)
    }
}
