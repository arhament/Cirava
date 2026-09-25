package com.cirava.app.domain.map

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.distanceMetersTo
import com.cirava.app.domain.place.Place

/**
 * What the person asked the camera to do. Owned by the ViewModel; the renderer never
 * decides where to look, it is told through [MapCameraPolicy].
 */
sealed interface CameraMode {
    /** Stay with this device's position as it moves. The default until the person pans. */
    data object Follow : CameraMode

    /** Show everyone who can be shown, at once. */
    data object FitAll : CameraMode

    /** Frame the whole route being previewed or followed. */
    data object FitRoute : CameraMode

    /** Look at one marker. */
    data class Focus(val markerId: String) : CameraMode

    /**
     * The person moved the map. Nothing — not an incoming location, not a new member —
     * moves it again until they choose Recenter, Everyone or a person.
     */
    data class Manual(val viewport: MapViewport) : CameraMode
}

/** Where the renderer should take the camera. */
sealed interface CameraTarget {
    data class Point(val viewport: MapViewport) : CameraTarget

    /** Frame all of these with padding. Always at least two coordinates further apart than [MapCameraPolicy.TIGHT_SPAN_METERS]. */
    data class Bounds(val coordinates: List<Coordinate>) : CameraTarget

    /** Leave the camera where it is. */
    data object Keep : CameraTarget
}

/**
 * Turns a [CameraMode] into a [CameraTarget] from what the map actually has to show.
 * Pure and total, so the rule "a person exploring the map is never overridden" is a
 * tested fact rather than a hope spread over composables.
 *
 * - `Manual` → `Keep`, unconditionally.
 * - `Focus` → that marker at street zoom, or — if it has gone — whatever `Follow` would do.
 * - `FitAll` → the people (this device and every drawn member): two or more spread wider
 *   than [TIGHT_SPAN_METERS] are framed; one, or a tight cluster, is a point; none falls
 *   back to `Follow`.
 * - `Follow` → this device's position; else the drawn members; else the first saved
 *   place; else the neutral world view. Never a fabricated position.
 */
object MapCameraPolicy {

    /** Below this spread, framing bounds would zoom in past what tiles can show; a point is more honest. */
    const val TIGHT_SPAN_METERS = 60.0

    fun target(
        mode: CameraMode,
        own: LocationPresentationModel,
        markers: List<MapMarker>,
        places: List<Place>,
        /** The route being previewed or followed, decoded. Empty when there is none. */
        routeShape: List<Coordinate> = emptyList()
    ): CameraTarget = when (mode) {
        is CameraMode.Manual -> CameraTarget.Keep
        CameraMode.FitRoute -> frame(routeShape) ?: follow(own, markers, places)
        is CameraMode.Focus -> markers.firstOrNull { it.id == mode.markerId }
            ?.let { CameraTarget.Point(MapViewport(it.coordinate, MapViewport.LOCATION_ZOOM)) }
            ?: follow(own, markers, places)
        CameraMode.FitAll -> frame(people(markers)) ?: follow(own, markers, places)
        CameraMode.Follow -> follow(own, markers, places)
    }

    private fun follow(own: LocationPresentationModel, markers: List<MapMarker>, places: List<Place>): CameraTarget {
        own.coordinate?.let { return CameraTarget.Point(MapViewport(it, MapViewport.LOCATION_ZOOM)) }
        frame(markers.filter { it.kind == MarkerKind.Member }.map { it.coordinate })?.let { return it }
        places.firstOrNull()?.let { return CameraTarget.Point(MapViewport(it.coordinate, MapViewport.PLACE_ZOOM)) }
        return CameraTarget.Point(MapViewport.World)
    }

    private fun people(markers: List<MapMarker>): List<Coordinate> =
        markers.filter { it.kind == MarkerKind.OwnLocation || it.kind == MarkerKind.Member }.map { it.coordinate }

    /** Bounds when there is something to frame; a point for one or a tight cluster; null for nothing. */
    private fun frame(coordinates: List<Coordinate>): CameraTarget? {
        if (coordinates.isEmpty()) return null
        if (coordinates.size == 1 || span(coordinates) <= TIGHT_SPAN_METERS) {
            return CameraTarget.Point(MapViewport(coordinates.first(), MapViewport.LOCATION_ZOOM))
        }
        return CameraTarget.Bounds(coordinates)
    }

    /** The widest distance between any two of the coordinates. Lists here are a handful of people. */
    fun span(coordinates: List<Coordinate>): Double {
        var widest = 0.0
        for (i in coordinates.indices) for (j in i + 1 until coordinates.size) {
            widest = maxOf(widest, coordinates[i].distanceMetersTo(coordinates[j]))
        }
        return widest
    }
}
