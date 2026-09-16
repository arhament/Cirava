package com.cirava.app.domain.place.search

import com.cirava.app.domain.location.Coordinate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What a search surface renders. */
sealed interface PlaceSearchState {
    data object Idle : PlaceSearchState
    data object Searching : PlaceSearchState
    data class Results(val query: String, val results: List<PlaceSearchResult>) : PlaceSearchState
    data class Failed(val error: PlaceSearchError) : PlaceSearchState
    data class Selected(val details: PlaceDetails) : PlaceSearchState
}

/**
 * The cost-control policy for provider search, independent of any provider
 * (docs/adr/0014): one session token per search, debounce, minimum length, in-flight
 * cancellation, deduplication of identical normalised queries, details fetched once
 * per selection, and the session dropped on selection or cancel. Deterministic under
 * a test dispatcher; the Google adapter, when it exists, plugs in underneath.
 */
class PlaceSearchCoordinator(
    private val dataSource: PlaceSearchDataSource,
    private val scope: CoroutineScope,
    private val debounce: Duration = 300.milliseconds
) {
    private val mutableState = MutableStateFlow<PlaceSearchState>(PlaceSearchState.Idle)
    val state: StateFlow<PlaceSearchState> = mutableState.asStateFlow()

    private var session: PlaceSearchSessionToken? = null
    private var inFlight: Job? = null
    private var lastSent: String? = null
    private var lastResults: List<PlaceSearchResult>? = null

    /** Provider round-trips made so far. Tests pin this; it is the cost. */
    var requestCount: Int = 0
        private set

    fun onQueryChanged(raw: String, biasNear: Coordinate? = null) {
        val text = PlaceSearchQuery.normalise(raw)
        inFlight?.cancel()
        if (text.length < PlaceSearchQuery.MIN_LENGTH) {
            mutableState.value = PlaceSearchState.Idle
            return
        }
        if (text.equals(lastSent, ignoreCase = true) && lastResults != null) {
            mutableState.value = PlaceSearchState.Results(text, lastResults!!)
            return
        }
        inFlight = scope.launch {
            delay(debounce)
            mutableState.value = PlaceSearchState.Searching
            val token = session ?: PlaceSearchSessionToken.generate().also { session = it }
            val query = PlaceSearchQuery(text, biasNear?.let(PlaceSearchQuery::coarsen))
            requestCount += 1
            when (val outcome = dataSource.autocomplete(query, token)) {
                is PlaceSearchOutcome.Ok -> {
                    lastSent = text
                    lastResults = outcome.value
                    mutableState.value =
                        if (outcome.value.isEmpty()) PlaceSearchState.Failed(PlaceSearchError.NoResults)
                        else PlaceSearchState.Results(text, outcome.value)
                }
                is PlaceSearchOutcome.Err -> mutableState.value = PlaceSearchState.Failed(outcome.error)
            }
        }
    }

    fun select(result: PlaceSearchResult) {
        inFlight?.cancel()
        val token = session ?: PlaceSearchSessionToken.generate()
        inFlight = scope.launch {
            mutableState.value = PlaceSearchState.Searching
            requestCount += 1
            val outcome = dataSource.details(result.ref, token)
            // The session ends with the details request whether it succeeded or not.
            session = null
            lastSent = null
            lastResults = null
            mutableState.value = when (outcome) {
                is PlaceSearchOutcome.Ok -> PlaceSearchState.Selected(outcome.value)
                is PlaceSearchOutcome.Err -> PlaceSearchState.Failed(outcome.error)
            }
        }
    }

    /** Abandons the search: the session is dropped, nothing further is sent. */
    fun cancel() {
        inFlight?.cancel()
        inFlight = null
        session = null
        lastSent = null
        lastResults = null
        mutableState.value = PlaceSearchState.Idle
    }
}
