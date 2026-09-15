package com.cirava.app.domain.location

import java.time.Instant

/**
 * A single positional reading. Pure domain model: no Android location APIs, no
 * permissions, no I/O. The location engine (Phase 3) will produce these; the UI
 * consumes them through [LocationAvailability].
 *
 * [accuracyMeters] is carried deliberately. Cirava renders an accuracy radius rather
 * than a bare dot, so a reading must never be presented as more certain than it is.
 */
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val recordedAt: Instant,
    val source: LocationSource,
    val precision: LocationPrecision
)

/**
 * Where a fix came from. Surfaced to users as quality context: a geofence transition
 * and a fresh GPS fix are both "recent" but say different things about where someone is.
 */
enum class LocationSource {
    Gps,
    Network,
    Fused,
    GeofenceTransition,
    ManualCheckIn
}

/**
 * How precise a fix is *allowed* to be, which is not the same as how accurate it is.
 *
 * [Approximate] is a legitimate, user-chosen state (zone-level sharing), not a
 * degradation. Presenting a deliberate choice as a fault would misrepresent the person
 * who made it.
 */
enum class LocationPrecision {
    Precise,
    Approximate
}
