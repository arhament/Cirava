package com.cirava.app.features.place

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.PlaceError
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceRules
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.PlaceStoreStatus
import com.cirava.app.domain.place.search.PlaceSearchError
import java.util.Locale

object PlaceCopy {

    fun scope(scope: PlaceScope): UiText = when (scope) {
        PlaceScope.Private -> res(R.string.place_copy_scope_private)
    }

    fun source(source: PlaceSource): UiText = when (source) {
        PlaceSource.UserCreated -> res(R.string.place_copy_source_user)
        PlaceSource.GooglePlace -> res(R.string.place_copy_source_search)
    }

    /** What a place is to its owner: "Home", "School", "Work", or just "Place". */
    fun kind(kind: PlaceKind): UiText = when (kind) {
        PlaceKind.Home -> res(R.string.place_copy_kind_home)
        PlaceKind.School -> res(R.string.place_copy_kind_school)
        PlaceKind.Work -> res(R.string.place_copy_kind_work)
        PlaceKind.Custom -> res(R.string.place_copy_kind_custom)
    }

    /** [kind] inside a sentence, where English writes it in lower case. */
    private fun kindInline(kind: PlaceKind): UiText = when (kind) {
        PlaceKind.Home -> res(R.string.place_copy_kind_home_inline)
        PlaceKind.School -> res(R.string.place_copy_kind_school_inline)
        PlaceKind.Work -> res(R.string.place_copy_kind_work_inline)
        PlaceKind.Custom -> res(R.string.place_copy_kind_custom_inline)
    }

    fun coordinate(c: Coordinate): String = String.format(Locale.US, "%.5f, %.5f", c.latitude, c.longitude)

    fun error(error: PlaceError): UiText = when (error) {
        PlaceError.NotFound -> res(R.string.place_copy_error_not_found)
        PlaceError.NotOwner -> res(R.string.place_copy_error_not_owner)
        is PlaceError.InvalidInput -> error.message.raw()
        is PlaceError.KindTaken -> res(R.string.place_copy_error_kind_taken, error.existing.name, kindInline(error.kind))
        PlaceError.StorageUnavailable -> res(R.string.place_copy_error_storage_unavailable)
    }

    fun storeStatus(status: PlaceStoreStatus): Pair<UiText, UiText>? = when (status) {
        PlaceStoreStatus.Loading, PlaceStoreStatus.Ready -> null
        PlaceStoreStatus.Corrupt -> res(R.string.place_copy_store_corrupt_title) to res(R.string.place_copy_store_corrupt_detail)
        PlaceStoreStatus.KeyUnavailable -> res(R.string.place_copy_store_locked_title) to res(R.string.place_copy_store_locked_detail)
    }

    /** Search is architecture only in this phase; every outcome has words so the surface never says "something went wrong". */
    fun searchError(error: PlaceSearchError): UiText = when (error) {
        PlaceSearchError.NotConfigured -> res(R.string.place_copy_search_not_configured)
        PlaceSearchError.NoNetwork -> res(R.string.place_copy_search_no_network)
        PlaceSearchError.Timeout -> res(R.string.place_copy_search_timeout)
        PlaceSearchError.QuotaExceeded -> res(R.string.place_copy_search_quota)
        PlaceSearchError.NoResults -> res(R.string.place_copy_search_no_results)
        PlaceSearchError.ProviderError -> res(R.string.place_copy_search_provider_error)
    }
}
