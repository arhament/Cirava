package com.cirava.app.data.place.search

import android.content.Context
import com.cirava.app.data.location.cloud.DeviceSituationSource
import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchDataSource
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchOutcome
import com.cirava.app.domain.place.search.PlaceSearchQuery
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchSessionToken
import com.cirava.app.domain.place.search.ProviderPlaceRef
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import com.google.android.libraries.places.api.Places
import com.google.android.libraries.places.api.model.AutocompleteSessionToken
import com.google.android.libraries.places.api.model.CircularBounds
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.net.FetchPlaceRequest
import com.google.android.libraries.places.api.net.FindAutocompletePredictionsRequest
import com.google.android.libraries.places.api.net.PlacesClient
import com.google.android.libraries.places.api.net.PlacesStatusCodes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * The Places SDK for Android (New) behind the domain's [PlaceSearchDataSource] — the only
 * file in the app that imports `com.google.android.libraries.places` (docs/adr/0014,
 * 0042). It converts, it never decides: the cost policy (debounce, minimum length,
 * dedup, one session per search, details once) is `PlaceSearchCoordinator`'s, and this
 * class only honours what it is handed.
 *
 * What leaves the device: the query text, the coarsened bias (already ~1 km, from the
 * domain), one opaque session token, and — on selection — a place id. What comes back
 * is reduced to [PlaceSearchResult] / [PlaceDetails] on the spot; no provider object
 * outlives the call. Exactly four fields are requested ([FIELDS]); nothing else is
 * billed. Errors are classified, never quoted.
 *
 * The SDK is initialised lazily, on the first request, with the manifest key handed
 * over for that one call; a build without a key never reaches this class because DI
 * binds the unavailable source instead.
 */
@Singleton
class GooglePlacesDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val configuration: ManifestMapConfiguration,
    private val situation: DeviceSituationSource
) : PlaceSearchDataSource {

    /** The domain's session token, mapped once to the SDK's. Dropped after details; bounded in case a search is abandoned. */
    private val sessions: MutableMap<String, AutocompleteSessionToken> =
        Collections.synchronizedMap(object : LinkedHashMap<String, AutocompleteSessionToken>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AutocompleteSessionToken>?) = size > MAX_OPEN_SESSIONS
        })

    @Volatile private var client: PlacesClient? = null

    private fun client(): PlacesClient? {
        client?.let { return it }
        synchronized(this) {
            client?.let { return it }
            if (!Places.isInitialized()) {
                val initialised = configuration.withKey { key -> Places.initializeWithNewPlacesApiEnabled(context, key); true }
                if (initialised != true) return null
            }
            return Places.createClient(context).also { client = it }
        }
    }

    private fun sdkToken(session: PlaceSearchSessionToken): AutocompleteSessionToken =
        sessions.getOrPut(session.expose()) { AutocompleteSessionToken.newInstance() }

    override suspend fun autocomplete(query: PlaceSearchQuery, session: PlaceSearchSessionToken): PlaceSearchOutcome<List<PlaceSearchResult>> {
        val client = client() ?: return PlaceSearchOutcome.Err(PlaceSearchError.NotConfigured)
        // Offline is known before asking: no request, no cost, the honest error.
        if (!situation.networkAvailable.value) return PlaceSearchOutcome.Err(PlaceSearchError.NoNetwork)
        val cancellation = CancellationTokenSource()
        val request = FindAutocompletePredictionsRequest.builder()
            .setQuery(query.text)
            .setSessionToken(sdkToken(session))
            .setCancellationToken(cancellation.token)
            .apply { query.biasNear?.let { setLocationBias(CircularBounds.newInstance(it.toLatLng(), BIAS_RADIUS_METERS)) } }
            .build()
        return await(client.findAutocompletePredictions(request), cancellation) { response ->
            response.autocompletePredictions.mapNotNull { p ->
                val primary = p.getPrimaryText(null)?.toString()?.trim().orEmpty()
                if (primary.isEmpty()) null
                else PlaceSearchResult(ProviderPlaceRef(p.placeId), primary, p.getSecondaryText(null)?.toString()?.trim()?.takeIf { it.isNotEmpty() })
            }
        }
    }

    override suspend fun details(choice: PlaceSearchResult, session: PlaceSearchSessionToken): PlaceSearchOutcome<PlaceDetails> {
        val client = client() ?: return PlaceSearchOutcome.Err(PlaceSearchError.NotConfigured)
        if (!situation.networkAvailable.value) return PlaceSearchOutcome.Err(PlaceSearchError.NoNetwork)
        val cancellation = CancellationTokenSource()
        // The session ends with this request whatever its outcome; the coordinator drops its side too.
        val token = sessions.remove(session.expose()) ?: AutocompleteSessionToken.newInstance()
        val request = FetchPlaceRequest.builder(choice.ref.value, FIELDS)
            .setSessionToken(token)
            .setCancellationToken(cancellation.token)
            .build()
        return await(client.fetchPlace(request), cancellation) { response ->
            val place = response.place
            val location = place.location ?: throw NoLocationException()
            detailsOf(choice, place.id, location.latitude, location.longitude, place.formattedAddress, place.attributions.orEmpty())
        }
    }

    /** Bridges a Play task to a coroutine: cancellation of the coroutine cancels the request; every failure becomes a named error. */
    private suspend fun <R, T> await(task: Task<R>, cancellation: CancellationTokenSource, convert: (R) -> T): PlaceSearchOutcome<T> =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancellation.cancel() }
            task.addOnSuccessListener { response ->
                if (!cont.isActive) return@addOnSuccessListener
                // A response this adapter cannot reduce (no location, no name, an invalid coordinate) is the provider's failure.
                val outcome: PlaceSearchOutcome<T> = runCatching { convert(response) }
                    .fold({ PlaceSearchOutcome.Ok(it) }, { PlaceSearchOutcome.Err(PlaceSearchError.ProviderError) })
                cont.resume(outcome)
            }
            task.addOnFailureListener { e -> if (cont.isActive) cont.resume(PlaceSearchOutcome.Err(classify(e))) }
            task.addOnCanceledListener { if (cont.isActive) cont.resume(PlaceSearchOutcome.Err(PlaceSearchError.ProviderError)) }
        }

    private class NoLocationException : Exception()

    companion object {
        /**
         * Exactly what `PlaceDetails` takes from the provider, all Essentials fields. The name is not
         * asked for: it comes from the chosen suggestion. Asking for `DISPLAY_NAME` (a Pro field) would
         * bill the whole search at "Place Details Enterprise + Atmosphere" (1,000 free a month) instead
         * of "Place Details Essentials" (10,000 free); see docs/ops/free-setup-guide.md.
         */
        val FIELDS: List<Place.Field> = listOf(Place.Field.ID, Place.Field.LOCATION, Place.Field.FORMATTED_ADDRESS)
        const val BIAS_RADIUS_METERS = 20_000.0
        private const val MAX_OPEN_SESSIONS = 8

        /** Play/Places status codes to the domain's named errors. No message text passes through. */
        fun classify(e: Throwable): PlaceSearchError = when (val code = (e as? ApiException)?.statusCode) {
            null -> PlaceSearchError.ProviderError
            CommonStatusCodes.NETWORK_ERROR -> PlaceSearchError.NoNetwork
            CommonStatusCodes.TIMEOUT -> PlaceSearchError.Timeout
            PlacesStatusCodes.OVER_QUERY_LIMIT -> PlaceSearchError.QuotaExceeded
            PlacesStatusCodes.NOT_FOUND -> PlaceSearchError.NoResults
            // REQUEST_DENIED (key/restriction), INVALID_REQUEST and everything unnamed: the provider could not answer.
            else -> PlaceSearchError.ProviderError
        }

        /** The details Cirava keeps: the suggestion's own text as the name, the provider's id, location and address. */
        fun detailsOf(
            choice: PlaceSearchResult,
            placeId: String?,
            latitude: Double,
            longitude: Double,
            formattedAddress: String?,
            attributions: List<String>
        ): PlaceDetails {
            val name = choice.primaryText.trim()
            require(name.isNotEmpty()) { "a suggestion always carries text" }
            return PlaceDetails(
                ref = ProviderPlaceRef(placeId?.takeIf { it.isNotBlank() } ?: choice.ref.value),
                name = name,
                coordinate = Coordinate(latitude, longitude),
                formattedAddress = formattedAddress?.trim()?.takeIf { it.isNotEmpty() },
                attributions = attributions
            )
        }

        private fun Coordinate.toLatLng() = LatLng(latitude, longitude)
    }
}
