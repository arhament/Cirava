package com.cirava.app.domain.map

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.place.PlaceId

/** Whether the map can be rendered at all. Read from the build, never assumed. */
enum class MapAvailability {
    /** No API key was configured for this build. The map is not initialised; the screen says so. */
    NotConfigured,
    Available
}

/** The one thing the app's map configuration can be asked. Implemented by reading the manifest. */
fun interface MapConfiguration {
    fun availability(): MapAvailability
}

enum class MarkerKind {
    OwnLocation,
    Place,
    Member
}

/**
 * One thing to draw, and everything a renderer needs to draw it honestly. Built only
 * by [MapPresenter] from Phase 5's presentation model, places and authorized member
 * locations; contains no platform, provider or authorization internals.
 *
 * The rule a renderer keeps: a coordinate is never drawn without its freshness and
 * accuracy where they apply, and [accessibleDescription] is the whole truth in words.
 */
data class MapMarker(
    val id: String,
    val kind: MarkerKind,
    val coordinate: Coordinate,
    val label: String,
    val freshness: LocationFreshness?,
    val accuracyRadiusMeters: Float?,
    val accuracyMode: LocationAccuracyMode?,
    val isLastKnown: Boolean,
    val accessibleDescription: String,
    val placeId: PlaceId? = null,
    val account: AccountId? = null
)

/** Where the camera looks. Owned by the ViewModel; the renderer follows it and reports gestures back. */
data class MapViewport(val center: Coordinate, val zoom: Float) {
    init {
        require(zoom in MIN_ZOOM..MAX_ZOOM) { "zoom must be within [$MIN_ZOOM, $MAX_ZOOM]" }
    }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 21f
        const val WORLD_ZOOM = 2f
        const val PLACE_ZOOM = 16f
        const val LOCATION_ZOOM = 16f

        /** Nothing to look at yet: a neutral world view, not a fake position. */
        val World = MapViewport(Coordinate(20.0, 0.0), WORLD_ZOOM)
    }
}

/**
 * Another person's location as this app would receive it, with the authorization
 * decision already made by the evaluator. There is no producer of these without a
 * backend; the type exists so the presenter's suppression rule is real and tested.
 */
data class MemberLocation(
    val account: AccountId,
    val presentation: LocationPresentationModel,
    val decision: Decision
)
