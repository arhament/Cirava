package com.cirava.app.data.place.search

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.ProviderPlaceRef
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.net.PlacesStatusCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The parts of the adapter that need no SDK client: every failure becomes a named
 * error with no provider text, the field mask stays at the Essentials tier, and the name
 * comes from the chosen suggestion.
 */
class GooglePlacesDataSourceTest {

    private fun api(code: Int) = ApiException(Status(code, "provider text that must not pass through"))

    @Test
    fun `status codes become the domain's named errors and nothing else`() {
        assertEquals(PlaceSearchError.NoNetwork, GooglePlacesDataSource.classify(api(CommonStatusCodes.NETWORK_ERROR)))
        assertEquals(PlaceSearchError.Timeout, GooglePlacesDataSource.classify(api(CommonStatusCodes.TIMEOUT)))
        assertEquals(PlaceSearchError.QuotaExceeded, GooglePlacesDataSource.classify(api(PlacesStatusCodes.OVER_QUERY_LIMIT)))
        assertEquals(PlaceSearchError.NoResults, GooglePlacesDataSource.classify(api(PlacesStatusCodes.NOT_FOUND)))
        assertEquals(PlaceSearchError.ProviderError, GooglePlacesDataSource.classify(api(PlacesStatusCodes.REQUEST_DENIED)))
        assertEquals(PlaceSearchError.ProviderError, GooglePlacesDataSource.classify(api(PlacesStatusCodes.INVALID_REQUEST)))
        assertEquals(PlaceSearchError.ProviderError, GooglePlacesDataSource.classify(api(CommonStatusCodes.INTERNAL_ERROR)))
        assertEquals(PlaceSearchError.ProviderError, GooglePlacesDataSource.classify(IllegalStateException("not an api exception")))
    }

    @Test
    fun `only the three Essentials fields are requested, never the display name`() {
        assertEquals(listOf(Place.Field.ID, Place.Field.LOCATION, Place.Field.FORMATTED_ADDRESS), GooglePlacesDataSource.FIELDS)
        // DISPLAY_NAME is a Pro field: asking for it bills the whole search at a tier with a tenth of the free amount.
        assertFalse(Place.Field.DISPLAY_NAME in GooglePlacesDataSource.FIELDS)
    }

    @Test
    fun `the chosen suggestion's text becomes the name, the provider gives id, location and address`() {
        val choice = PlaceSearchResult(ProviderPlaceRef("ChIJ-old"), "  Centaurus Mall ", "Jinnah Avenue, Islamabad")
        val details = GooglePlacesDataSource.detailsOf(choice, "ChIJ-new", 33.7077, 73.0498, " Jinnah Ave, F-8/4, Islamabad ", listOf("Listing by X"))
        assertEquals(PlaceDetails(ProviderPlaceRef("ChIJ-new"), "Centaurus Mall", Coordinate(33.7077, 73.0498), "Jinnah Ave, F-8/4, Islamabad", listOf("Listing by X")), details)
    }

    @Test
    fun `a missing id keeps the suggestion's, a blank address is no address`() {
        val choice = PlaceSearchResult(ProviderPlaceRef("ChIJ-pick"), "Home", null)
        val details = GooglePlacesDataSource.detailsOf(choice, null, 1.0, 2.0, "   ", emptyList())
        assertEquals(ProviderPlaceRef("ChIJ-pick"), details.ref)
        assertNull(details.formattedAddress)
        assertEquals("Home", details.name)
    }
}
