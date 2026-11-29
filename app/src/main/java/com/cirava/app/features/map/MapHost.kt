package com.cirava.app.features.map

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.map.CameraMode
import com.cirava.app.domain.map.CameraTarget
import com.cirava.app.domain.map.HiddenPerson
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceStoreStatus
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/** A pending "pick a point on the map" for an existing place. */
data class PickTarget(val placeId: PlaceId, val placeName: String)

/** Whose locations the map shows: everyone who shares with this person, or one circle's members. */
sealed interface MapScope {
    data object Everyone : MapScope
    data class Circle(val id: CircleId) : MapScope
}

/** A circle the person can scope the map to. */
data class CircleChoice(val id: CircleId, val name: String)

/**
 * How current the picture of other people is. [confirmedAt] is when the server last
 * confirmed it (null: only a cache); [problem] is why the latest attempt to confirm
 * failed, if it did. Valid local state is never erased by a problem — it is dated.
 */
data class ConfirmationNote(val confirmedAt: Instant?, val problem: RemoteLocationUnavailableReason?)

data class MapScreenState(
    val availability: MapAvailability,
    val storeStatus: PlaceStoreStatus,
    val own: LocationPresentationModel,
    /** What this device is doing with its own location, from the location cloud. */
    val publication: LocationPublicationState,
    /** False on a build without a backend: nobody can share with this person yet. */
    val hasBackend: Boolean,
    val circles: List<CircleChoice>,
    val scope: MapScope,
    val markers: List<MapMarker>,
    /** People in scope who are not drawn, each with the one reason the viewer may know. */
    val hidden: List<HiddenPerson>,
    val note: ConfirmationNote?,
    val cameraMode: CameraMode,
    val camera: CameraTarget,
    /** The canvas has drawn its first frame; until then a calm loading treatment covers it. */
    val mapLoaded: Boolean,
    val selectedMarkerId: String?,
    val pickTarget: PickTarget?,
    /** The reader's own names for people (messaging labels); applied by the screen, not the presenter. */
    val names: Map<AccountId, String> = emptyMap()
) {
    val selected: MapMarker? get() = markers.firstOrNull { it.id == selectedMarkerId }
    val followsUser: Boolean get() = cameraMode == CameraMode.Follow
    val memberCount: Int get() = markers.count { it.account != null }
}

private val NoAddresses: StateFlow<Map<String, String>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

/** One-off outcomes the navigation host acts on. */
sealed interface MapEvent {
    data class CreatePlaceAt(val coordinate: Coordinate) : MapEvent
    data class PlaceMoved(val placeId: PlaceId) : MapEvent
    data class Failed(val text: UiText) : MapEvent
}

/**
 * What the map screen needs from whoever drives it. `MapViewModel` is the production
 * implementation; the screen and the navigation host depend only on this.
 */
interface MapHost {
    val state: StateFlow<MapScreenState>
    val event: StateFlow<MapEvent?>
    /** A short address per drawn person (marker id → words), when the phone could name the place (2026-11-29). */
    val addresses: StateFlow<Map<String, String>> get() = NoAddresses
    /** [account]'s recent places, as the server lets this viewer read them (2026-11-29). */
    suspend fun history(account: AccountId): com.cirava.app.domain.map.PersonHistory = com.cirava.app.domain.map.PersonHistory.Unavailable

    /** The person panned or zoomed. Nothing moves the camera again until they ask. */
    fun onUserMovedCamera(viewport: MapViewport)
    fun recenter()
    fun showEveryone()
    fun focus(markerId: String)
    fun select(markerId: String?)
    fun setScope(scope: MapScope)
    fun mapLoaded(loaded: Boolean)

    /** A point was chosen — by long-press or the "here" button. Creates, or moves [PickTarget]. */
    fun pick(coordinate: Coordinate)
    fun beginMove(placeId: PlaceId, placeName: String)
    fun cancelPick()
    fun consumeEvent()
}
