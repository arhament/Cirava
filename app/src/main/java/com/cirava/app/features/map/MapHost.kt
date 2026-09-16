package com.cirava.app.features.map

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceStoreStatus
import kotlinx.coroutines.flow.StateFlow

/** A pending "pick a point on the map" for an existing place. */
data class PickTarget(val placeId: PlaceId, val placeName: String)

data class MapScreenState(
    val availability: MapAvailability,
    val storeStatus: PlaceStoreStatus,
    val own: LocationPresentationModel,
    val markers: List<MapMarker>,
    val viewport: MapViewport,
    /** True until the person pans; while true the camera follows their position. */
    val followsUser: Boolean,
    val selectedMarkerId: String?,
    val pickTarget: PickTarget?
) {
    val selected: MapMarker? get() = markers.firstOrNull { it.id == selectedMarkerId }
}

/** One-off outcomes the navigation host acts on. */
sealed interface MapEvent {
    data class CreatePlaceAt(val coordinate: Coordinate) : MapEvent
    data class PlaceMoved(val placeId: PlaceId) : MapEvent
    data class Failed(val text: String) : MapEvent
}

/**
 * What the map screen needs from whoever drives it. `MapViewModel` is the production
 * implementation; the screen and the navigation host depend only on this.
 */
interface MapHost {
    val state: StateFlow<MapScreenState>
    val event: StateFlow<MapEvent?>

    /** The person panned or zoomed. Followed until [recenter]. */
    fun onUserMovedCamera(viewport: MapViewport)
    fun recenter()
    fun select(markerId: String?)

    /** A point was chosen — by long-press or the "here" button. Creates, or moves [PickTarget]. */
    fun pick(coordinate: Coordinate)
    fun beginMove(placeId: PlaceId, placeName: String)
    fun cancelPick()
    fun consumeEvent()
}
