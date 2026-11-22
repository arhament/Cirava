package com.cirava.app.features.place

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceStoreStatus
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
}
