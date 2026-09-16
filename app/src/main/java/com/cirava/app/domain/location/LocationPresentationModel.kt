package com.cirava.app.domain.location

import java.time.Instant

/** The one thing a surface can offer to change a location state. */
enum class LocationRemediation {
    RequestPermission,
    OpenAppSettings,
    OpenLocationSettings,
    StartCollecting,
    StopCollecting
}

/**
 * Everything a surface — including a future map — needs to render a location
 * honestly, and nothing else. Vendor-neutral by construction: no map SDK type
 * appears here, so the map provider stays replaceable.
 *
 * The rule a consumer must keep: no [coordinate] is drawn without its
 * [accuracyRadiusMeters] (when present), its [accuracyMode], its [freshness] and its
 * [ageLabel]. A dot without context is exactly what this contract exists to prevent.
 */
data class LocationPresentationModel(
    val headline: String,
    val detail: String?,
    val remediation: LocationRemediation?,
    val coordinate: Coordinate?,
    val accuracyRadiusMeters: Float?,
    val accuracyMode: LocationAccuracyMode?,
    val freshness: LocationFreshness?,
    val ageLabel: String?,
    val capturedAt: Instant?,
    val source: LocationSource?,
    val isLastKnown: Boolean,
    val isCollecting: Boolean,
    val caveats: List<String>
)
