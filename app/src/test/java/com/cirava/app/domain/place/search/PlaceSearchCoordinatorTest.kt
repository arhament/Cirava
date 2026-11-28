package com.cirava.app.domain.place.search

import com.cirava.app.domain.location.Coordinate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/**
 * The cost-control policy against a fake provider: every rule in ADR 0014 is one
 * request count that must not grow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSearchCoordinatorTest {

    private class FakeProvider : PlaceSearchDataSource {
        val autocompleteCalls = mutableListOf<Pair<PlaceSearchQuery, String>>()
        val detailCalls = mutableListOf<Pair<ProviderPlaceRef, String>>()
        var results: List<PlaceSearchResult> = listOf(PlaceSearchResult(ProviderPlaceRef("ref1"), "Cafe", "Street"))
        var error: PlaceSearchError? = null

        override suspend fun autocomplete(query: PlaceSearchQuery, session: PlaceSearchSessionToken): PlaceSearchOutcome<List<PlaceSearchResult>> {
            autocompleteCalls += query to session.expose()
            return error?.let { PlaceSearchOutcome.Err(it) } ?: PlaceSearchOutcome.Ok(results)
        }

        override suspend fun details(choice: PlaceSearchResult, session: PlaceSearchSessionToken): PlaceSearchOutcome<PlaceDetails> {
            detailCalls += choice.ref to session.expose()
            return error?.let { PlaceSearchOutcome.Err(it) }
                ?: PlaceSearchOutcome.Ok(PlaceDetails(choice.ref, choice.primaryText, Coordinate(1.0, 2.0), "1 Street", listOf("Listing by X")))
        }
    }

    private fun coordinatorTest(block: suspend TestScope.(FakeProvider, PlaceSearchCoordinator) -> Unit) = runTest {
        val provider = FakeProvider()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val coordinator = PlaceSearchCoordinator(provider, scope, debounce = 300.milliseconds)
        try {
            block(provider, coordinator)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `nothing is sent below the minimum length`() = coordinatorTest { provider, c ->
        c.onQueryChanged("ca")
        advanceUntilIdle()
        assertEquals(0, provider.autocompleteCalls.size)
        assertEquals(PlaceSearchState.Idle, c.state.value)
    }

    @Test
    fun `typing is debounced into one request with a normalised query`() = coordinatorTest { provider, c ->
        c.onQueryChanged("caf")
        advanceTimeBy(100)
        c.onQueryChanged("cafe ")
        advanceTimeBy(100)
        c.onQueryChanged("  cafe   corner ")
        advanceUntilIdle()
        assertEquals(1, provider.autocompleteCalls.size)
        assertEquals("cafe corner", provider.autocompleteCalls.single().first.text)
        assertEquals(1, c.requestCount)
        assertTrue(c.state.value is PlaceSearchState.Results)
    }

    @Test
    fun `an identical query is answered from the last result without a request`() = coordinatorTest { provider, c ->
        c.onQueryChanged("cafe")
        advanceUntilIdle()
        c.onQueryChanged("Cafe")
        advanceUntilIdle()
        assertEquals(1, provider.autocompleteCalls.size)
    }

    @Test
    fun `one session token spans autocomplete and details, then is dropped`() = coordinatorTest { provider, c ->
        c.onQueryChanged("cafe")
        advanceUntilIdle()
        c.select(provider.results.single())
        advanceUntilIdle()
        val autocompleteToken = provider.autocompleteCalls.single().second
        assertEquals(autocompleteToken, provider.detailCalls.single().second)
        assertTrue(c.state.value is PlaceSearchState.Selected)

        // A new search after selection is a new session.
        c.onQueryChanged("park")
        advanceUntilIdle()
        assertNotEquals(autocompleteToken, provider.autocompleteCalls.last().second)
    }

    @Test
    fun `cancel drops the session and sends nothing further`() = coordinatorTest { provider, c ->
        c.onQueryChanged("cafe")
        advanceTimeBy(100)
        c.cancel()
        advanceUntilIdle()
        assertEquals(0, provider.autocompleteCalls.size)
        assertEquals(PlaceSearchState.Idle, c.state.value)
    }

    @Test
    fun `the bias coordinate is coarsened before it leaves the domain`() = coordinatorTest { provider, c ->
        c.onQueryChanged("cafe", biasNear = Coordinate(48.85837, 2.29448))
        advanceUntilIdle()
        assertEquals(Coordinate(48.86, 2.29), provider.autocompleteCalls.single().first.biasNear)
    }

    @Test
    fun `errors and empty results are named, never generic`() = coordinatorTest { provider, c ->
        provider.error = PlaceSearchError.NoNetwork
        c.onQueryChanged("cafe")
        advanceUntilIdle()
        assertEquals(PlaceSearchState.Failed(PlaceSearchError.NoNetwork), c.state.value)

        provider.error = null
        provider.results = emptyList()
        c.onQueryChanged("nowhere")
        advanceUntilIdle()
        assertEquals(PlaceSearchState.Failed(PlaceSearchError.NoResults), c.state.value)
    }

    @Test
    fun `the production binding says not configured and never leaves the device`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val c = PlaceSearchCoordinator(UnavailablePlaceSearchDataSource, scope, debounce = 0.milliseconds)
        c.onQueryChanged("cafe")
        advanceUntilIdle()
        assertEquals(PlaceSearchState.Failed(PlaceSearchError.NotConfigured), c.state.value)
        scope.cancel()
    }

    @Test
    fun `a session token is unguessable and redacted`() {
        val a = PlaceSearchSessionToken.generate()
        val b = PlaceSearchSessionToken.generate()
        assertNotEquals(a.expose(), b.expose())
        assertFalse(a.toString().contains(a.expose()))
        assertTrue(a.expose().length >= 20)
    }
}
