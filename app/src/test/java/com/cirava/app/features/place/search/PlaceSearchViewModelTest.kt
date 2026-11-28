package com.cirava.app.features.place.search

import com.cirava.app.testing.en
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.PasskeyCeremonyStart
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.LocationTelemetry
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.PlaceStoreStatus
import com.cirava.app.domain.place.PlaceVisibility
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchDataSource
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchOutcome
import com.cirava.app.domain.place.search.PlaceSearchQuery
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchSessionToken
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.domain.place.search.ProviderPlaceRef
import com.cirava.app.domain.place.search.UnavailablePlaceSearchDataSource
import com.cirava.app.features.location.OwnLocationPresenter
import com.cirava.app.features.place.PlaceMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The search screen's driver over a fake provider: the domain's cost policy is honoured
 * (one autocomplete after the debounce, one details on selection), a saved place is
 * the person's own with the provider's id and the confirmed kind, a second Home is
 * refused with words, and the unavailable binding is reported as such.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSearchViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val now = Instant.parse("2026-09-20T12:00:00Z")
    private val me = AccountId("acct_me")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private class Identity(initial: SessionState) : IdentityRepository {
        val state = MutableStateFlow(initial)
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private class MemoryRepository : PlaceRepository {
        val store = MutableStateFlow<Map<PlaceId, Place>>(emptyMap())
        override val status: StateFlow<PlaceStoreStatus> = MutableStateFlow(PlaceStoreStatus.Ready)
        override fun observePlacesFor(owner: AccountId): Flow<List<Place>> = store.map { m -> m.values.filter { PlaceVisibility.canView(owner, it) }.sortedBy { it.createdAt } }
        override suspend fun getPlace(id: PlaceId): Place? = store.value[id]
        override suspend fun savePlace(place: Place) { store.value = store.value + (place.id to place) }
        override suspend fun deletePlace(id: PlaceId) { store.value = store.value - id }
        override suspend fun reset() { store.value = emptyMap() }
    }

    private class NoLocation : LocationRepository {
        override val state: StateFlow<OwnLocationState> = MutableStateFlow(
            OwnLocationState(CollectionMode.Idle, LocationSystemStatus(LocationPermissionStatus.Precise, true, false, false), EnginePhase.Idle, null, false, LocationTelemetry.Snapshot.Empty)
        )
        override fun setMode(mode: CollectionMode) = Unit
        override fun refreshSystemStatus() = Unit
    }

    /** A provider that answers from a table and counts what it was asked. */
    private class FakeProvider : PlaceSearchDataSource {
        val autocompletes = mutableListOf<PlaceSearchQuery>()
        val details = mutableListOf<ProviderPlaceRef>()
        val sessions = mutableSetOf<String>()
        override suspend fun autocomplete(query: PlaceSearchQuery, session: PlaceSearchSessionToken): PlaceSearchOutcome<List<PlaceSearchResult>> {
            autocompletes += query; sessions += session.expose()
            return PlaceSearchOutcome.Ok(listOf(PlaceSearchResult(ProviderPlaceRef("ChIJ-school"), "Lycée Voltaire", "Paris")))
        }
        override suspend fun details(choice: PlaceSearchResult, session: PlaceSearchSessionToken): PlaceSearchOutcome<PlaceDetails> {
            details += choice.ref; sessions += session.expose()
            return PlaceSearchOutcome.Ok(PlaceDetails(choice.ref, choice.primaryText, Coordinate(48.86, 2.38), "101 Avenue de la République, Paris", listOf("Listing by Example")))
        }
    }

    private val identity = Identity(SessionState.Authenticated(Session(me, DeviceId("d1"), AuthenticationMethod.EmailCode, now, now.plusSeconds(3600))))
    private val repo = MemoryRepository()
    private val service = PlaceService(repo, clock)
    private val presenter = OwnLocationPresenter(NoLocation(), FreshnessPolicy.InitialDefaults, clock)

    @Test
    fun `typing debounces into one autocomplete, selecting fetches details once, saving keeps the confirmed place`() = runTest(dispatcher) {
        val provider = FakeProvider()
        val vm = PlaceSearchViewModel(identity, provider, service, presenter, this)
        val collecting = launch { vm.state.collect {} }
        vm.onQueryChanged("Ly"); vm.onQueryChanged("Lyc"); vm.onQueryChanged("Lycé")
        advanceTimeBy(100); assertEquals(0, provider.autocompletes.size)
        advanceTimeBy(400); advanceUntilIdle()
        assertEquals(1, provider.autocompletes.size)
        assertEquals("Lycé", provider.autocompletes.single().text)
        assertNull("no position, so no bias leaves the device", provider.autocompletes.single().biasNear)
        val results = vm.state.value.search as PlaceSearchState.Results
        vm.select(results.results.single()); advanceUntilIdle()
        assertEquals(listOf(ProviderPlaceRef("ChIJ-school")), provider.details)
        assertEquals(1, provider.sessions.size)
        assertEquals(2, vm.requestCount)
        assertTrue(vm.state.value.search is PlaceSearchState.Selected)

        vm.save("Voltaire", PlaceKind.School); advanceUntilIdle()
        val saved = repo.observePlacesFor(me).first().single()
        assertEquals("Voltaire", saved.name)
        assertEquals(PlaceKind.School, saved.kind)
        assertEquals(PlaceSource.GooglePlace, saved.source)
        assertEquals(ProviderPlaceRef("ChIJ-school"), saved.providerRef)
        assertEquals("101 Avenue de la République, Paris", saved.address)
        assertEquals(Coordinate(48.86, 2.38), saved.coordinate)
        assertEquals(saved.id, vm.state.value.created)
        assertEquals("Place saved", (vm.state.value.message as PlaceMessage.Success).text.en())
        // The search is over: no further request, the box is empty again.
        assertEquals(PlaceSearchState.Idle, vm.state.value.search)
        assertEquals("", vm.state.value.query)
        assertEquals(2, vm.requestCount)
        collecting.cancel()
    }

    @Test
    fun `a second home is refused with the name of the first, and nothing is stored`() = runTest(dispatcher) {
        service.create(me, "Flat", Coordinate(48.8, 2.3), kind = PlaceKind.Home)
        val provider = FakeProvider()
        val vm = PlaceSearchViewModel(identity, provider, service, presenter, this)
        val collecting = launch { vm.state.collect {} }
        vm.onQueryChanged("Lycée"); advanceTimeBy(400); advanceUntilIdle()
        vm.select((vm.state.value.search as PlaceSearchState.Results).results.single()); advanceUntilIdle()
        vm.save("Voltaire", PlaceKind.Home); advanceUntilIdle()
        val message = vm.state.value.message as PlaceMessage.Failure
        assertTrue(message.text.en(), message.text.en().contains("“Flat” is already your home"))
        assertEquals(1, repo.observePlacesFor(me).first().size)
        assertNull(vm.state.value.created)
        assertTrue("the selection stays so the person can pick another kind", vm.state.value.search is PlaceSearchState.Selected)
        collecting.cancel()
    }

    @Test
    fun `cancel drops the search and sends nothing more`() = runTest(dispatcher) {
        val provider = FakeProvider()
        val vm = PlaceSearchViewModel(identity, provider, service, presenter, this)
        val collecting = launch { vm.state.collect {} }
        vm.onQueryChanged("Lycée"); advanceTimeBy(100)
        vm.cancel(); advanceUntilIdle()
        assertEquals(0, provider.autocompletes.size)
        assertEquals(PlaceSearchState.Idle, vm.state.value.search)
        assertEquals("", vm.state.value.query)
        collecting.cancel()
    }

    @Test
    fun `the unavailable binding is reported and never asked`() = runTest(dispatcher) {
        val vm = PlaceSearchViewModel(identity, UnavailablePlaceSearchDataSource, service, presenter, this)
        val collecting: Job = launch { vm.state.collect {} }
        advanceUntilIdle()
        assertFalse(vm.state.value.available)
        vm.onQueryChanged("Lycée"); advanceTimeBy(400); advanceUntilIdle()
        assertEquals(PlaceSearchState.Failed(PlaceSearchError.NotConfigured), vm.state.value.search)
        collecting.cancel()
    }
}
