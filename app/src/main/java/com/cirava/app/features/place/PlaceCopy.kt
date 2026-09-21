package com.cirava.app.features.place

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

    fun scope(scope: PlaceScope): String = when (scope) {
        PlaceScope.Private -> "Private — only you"
    }

    fun source(source: PlaceSource): String = when (source) {
        PlaceSource.UserCreated -> "Added by you"
        PlaceSource.GooglePlace -> "Found with place search, saved by you"
    }

    fun kind(kind: PlaceKind): String = PlaceRules.label(kind)

    fun coordinate(c: Coordinate): String = String.format(Locale.US, "%.5f, %.5f", c.latitude, c.longitude)

    fun error(error: PlaceError): String = when (error) {
        PlaceError.NotFound -> "That place no longer exists."
        PlaceError.NotOwner -> "Only the person who added a place can change it."
        is PlaceError.InvalidInput -> error.message
        is PlaceError.KindTaken -> "“${error.existing.name}” is already your ${PlaceRules.label(error.kind).lowercase()}. Change that place first if this one should take its place."
        PlaceError.StorageUnavailable -> "Saved places can't be written on this device right now."
    }

    fun storeStatus(status: PlaceStoreStatus): Pair<String, String>? = when (status) {
        PlaceStoreStatus.Loading, PlaceStoreStatus.Ready -> null
        PlaceStoreStatus.Corrupt -> "Saved places can't be read" to
            "The stored file failed its integrity check, so nothing in it is trusted. You can clear it and start again; there is no way to recover it."
        PlaceStoreStatus.KeyUnavailable -> "Saved places are locked" to
            "The key protecting them is no longer available on this phone. You can clear them and start again."
    }

    /** Search is architecture only in this phase; every outcome has words so the surface never says "something went wrong". */
    fun searchError(error: PlaceSearchError): String = when (error) {
        PlaceSearchError.NotConfigured -> "Place search isn't available on this build yet."
        PlaceSearchError.NoNetwork -> "You're offline. Saved places still work; search needs a connection."
        PlaceSearchError.Timeout -> "Search took too long. Try again."
        PlaceSearchError.QuotaExceeded -> "Search is temporarily unavailable. Try again later."
        PlaceSearchError.NoResults -> "No places match that."
        PlaceSearchError.ProviderError -> "The place provider couldn't answer. Try again."
    }
}
