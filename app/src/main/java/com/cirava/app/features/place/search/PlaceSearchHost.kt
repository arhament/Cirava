package com.cirava.app.features.place.search

import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.features.place.PlaceMessage
import kotlinx.coroutines.flow.StateFlow

data class PlaceSearchUi(
    val query: String,
    val search: PlaceSearchState,
    /** True on a build without a provider: the screen says so instead of offering a box that cannot answer. */
    val available: Boolean,
    val saving: Boolean,
    val message: PlaceMessage?,
    /** Set once a place was saved from a selection; the host navigates to it and consumes this. */
    val created: PlaceId?
)

/**
 * What the search screen needs from whoever drives it. `PlaceSearchViewModel` is the
 * production implementation over the domain's `PlaceSearchCoordinator`.
 */
interface PlaceSearchHost {
    val state: StateFlow<PlaceSearchUi>

    fun onQueryChanged(text: String)
    fun select(result: PlaceSearchResult)

    /** Back from a selection to typing; the finished session is not reused. */
    fun clearSelection()

    /** Saves the selected place as the person's own, with the name and kind they confirmed. */
    fun save(name: String, kind: PlaceKind)

    /** Leaving the screen: the session is dropped and nothing further is sent. */
    fun cancel()
    fun clearMessage()
    fun consumeCreated()
}
