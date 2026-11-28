package com.cirava.app.domain.place.search

import com.cirava.app.domain.location.Coordinate
import java.security.SecureRandom
import java.util.Base64

/**
 * A provider's own identifier for a place. The only provider datum Cirava may keep
 * without limit (place IDs are exempt from provider caching restrictions); everything
 * else fetched about a place is transient.
 */
@JvmInline
value class ProviderPlaceRef(val value: String)

/**
 * One autocomplete/details billing session. Generated per search, sent with every
 * request in it, and dropped when a result is chosen or the search is abandoned —
 * never reused. Redacted on print.
 */
class PlaceSearchSessionToken private constructor(private val value: String) {
    fun expose(): String = value
    override fun toString(): String = "PlaceSearchSessionToken(***)"

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): PlaceSearchSessionToken {
            val bytes = ByteArray(16).also(random::nextBytes)
            return PlaceSearchSessionToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
        }
    }
}

/**
 * What is sent to a provider. [text] is normalised (trimmed, single-spaced,
 * case-folded for deduplication); [biasNear] is optional and, when present, is the
 * one Phase 6 path that would send a coordinate off-device — so it is coarsened to two
 * decimals (~1 km) before it leaves the domain.
 */
data class PlaceSearchQuery(val text: String, val biasNear: Coordinate?) {
    companion object {
        const val MIN_LENGTH = 3

        fun normalise(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

        fun coarsen(coordinate: Coordinate): Coordinate =
            Coordinate(round2(coordinate.latitude), round2(coordinate.longitude))

        private fun round2(value: Double): Double = Math.round(value * 100.0) / 100.0
    }
}

/** One suggestion. Text only; no coordinate is known until details are fetched. */
data class PlaceSearchResult(
    val ref: ProviderPlaceRef,
    val primaryText: String,
    val secondaryText: String?
)

/**
 * The smallest useful detail set. [name] is the text of the suggestion the person
 * chose; the provider is asked only for id, location and formatted address (the cheapest
 * detail tier: a provider's display name is billed at a higher one). Nothing else is
 * modelled, so nothing else can be requested by accident. [attributions] must be shown
 * wherever these details are.
 */
data class PlaceDetails(
    val ref: ProviderPlaceRef,
    val name: String,
    val coordinate: Coordinate,
    val formattedAddress: String?,
    val attributions: List<String>
)

/** Every way search can fail, each with its own honest explanation. No provider text passes through. */
enum class PlaceSearchError {
    NotConfigured,
    NoNetwork,
    Timeout,
    QuotaExceeded,
    NoResults,
    ProviderError
}

sealed interface PlaceSearchOutcome<out T> {
    data class Ok<T>(val value: T) : PlaceSearchOutcome<T>
    data class Err(val error: PlaceSearchError) : PlaceSearchOutcome<Nothing>
}

/**
 * The provider boundary for discovery. The domain and UI depend on this and never on
 * a provider client. Phase 6 binds [UnavailablePlaceSearchDataSource]; the Google
 * adapter is Phase 6b, gated on a restricted key, billing and attribution review
 * (docs/adr/0014).
 */
interface PlaceSearchDataSource {
    suspend fun autocomplete(query: PlaceSearchQuery, session: PlaceSearchSessionToken): PlaceSearchOutcome<List<PlaceSearchResult>>
    /** Details of the suggestion [choice]; its [PlaceSearchResult.primaryText] becomes the place's name. */
    suspend fun details(choice: PlaceSearchResult, session: PlaceSearchSessionToken): PlaceSearchOutcome<PlaceDetails>
}

/** The production binding until a provider exists: every call says so, nothing leaves the device. */
object UnavailablePlaceSearchDataSource : PlaceSearchDataSource {
    override suspend fun autocomplete(query: PlaceSearchQuery, session: PlaceSearchSessionToken): PlaceSearchOutcome<List<PlaceSearchResult>> =
        PlaceSearchOutcome.Err(PlaceSearchError.NotConfigured)

    override suspend fun details(choice: PlaceSearchResult, session: PlaceSearchSessionToken): PlaceSearchOutcome<PlaceDetails> =
        PlaceSearchOutcome.Err(PlaceSearchError.NotConfigured)
}
