package com.cirava.app.data.place.search

import com.cirava.app.domain.place.search.PlaceSearchError
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.net.PlacesStatusCodes
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The parts of the adapter that need no SDK client: every failure becomes a named
 * error with no provider text, and the field mask is exactly what `PlaceDetails` models.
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
    fun `exactly the four modelled fields are requested`() {
        assertEquals(listOf(Place.Field.ID, Place.Field.DISPLAY_NAME, Place.Field.LOCATION, Place.Field.FORMATTED_ADDRESS), GooglePlacesDataSource.FIELDS)
    }
}
