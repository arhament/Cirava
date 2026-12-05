package com.cirava.app.features.place

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceStoreStatus
import com.cirava.app.domain.circle.CircleId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PlacesListState(
    val status: PlaceStoreStatus,
    val places: List<Place>
)

sealed interface PlaceMessage {
    data class Success(val text: UiText) : PlaceMessage
    data class Failure(val text: UiText) : PlaceMessage
}

/**
 * What the place screens need from whoever drives them. `PlacesViewModel` is the
 * production implementation; the navigation host depends only on this.
 */
interface PlacesHost {
    val list: StateFlow<PlacesListState>
    val detail: StateFlow<Place?>
    val message: StateFlow<PlaceMessage?>
    val created: StateFlow<PlaceId?>

    fun select(id: PlaceId?)
    fun clearMessage()
    fun consumeCreated()

    fun create(name: String, coordinate: Coordinate, kind: PlaceKind = PlaceKind.Custom)
    fun rename(id: PlaceId, name: String)
    fun setKind(id: PlaceId, kind: PlaceKind)
    fun delete(id: PlaceId)

    /** Discards an unreadable store. Only from an explicit, explained tap. */
    fun resetStore()

    /** "Tell my circle when I arrive / leave" for the selected place ([PlaceAlerts]). */
    val alerts: StateFlow<PlaceAlertsState> get() = MutableStateFlow(PlaceAlertsState.Unavailable)

    /** Turns one switch on or off. [message] is the sentence shown beside it, sent to the circle each time. */
    fun setPlaceAlert(place: PlaceId, circle: CircleId, arrive: Boolean, on: Boolean, message: String) {}

    fun reloadPlaceAlerts() {}
}
