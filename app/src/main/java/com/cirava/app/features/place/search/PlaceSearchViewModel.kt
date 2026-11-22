package com.cirava.app.features.place.search

import com.cirava.app.core.text.res
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceOutcome
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.domain.place.search.PlaceSearchCoordinator
import com.cirava.app.domain.place.search.PlaceSearchDataSource
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.domain.place.search.UnavailablePlaceSearchDataSource
import com.cirava.app.features.location.OwnLocationPresenter
import com.cirava.app.features.place.PlaceCopy
import com.cirava.app.features.place.PlaceMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Drives the search screen through the domain's [PlaceSearchCoordinator] — the cost
 * policy lives there, tested, and this class adds only what a screen needs: the typed
 * text, the save step, and messages. The bias sent with a query is this device's
 * position if it has one; the coordinator coarsens it to ~1 km before it leaves.
 *
 * A saved place keeps the name and kind the person confirmed, the coordinate and
 * address from the details, and the provider's id (docs/adr/0014 data policy); the
 * provider response itself is gone once the screen moves on.
 */
@HiltViewModel
class PlaceSearchViewModel(
    identity: IdentityRepository,
    dataSource: PlaceSearchDataSource,
    private val service: PlaceService,
    private val location: OwnLocationPresenter,
    /** Tests hand in a test scope so the debounce is virtual time; production uses the ViewModel's. */
    coordinatorScope: CoroutineScope?
) : ViewModel(), PlaceSearchHost {

    @Inject
    constructor(identity: IdentityRepository, dataSource: PlaceSearchDataSource, service: PlaceService, location: OwnLocationPresenter) :
        this(identity, dataSource, service, location, null)

    private val coordinator = PlaceSearchCoordinator(dataSource, coordinatorScope ?: viewModelScope)

    /** Provider round-trips so far; the number tests pin, the cost. */
    val requestCount: Int get() = coordinator.requestCount
    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val query = MutableStateFlow("")
    private val saving = MutableStateFlow(false)
    private val message = MutableStateFlow<PlaceMessage?>(null)
    private val created = MutableStateFlow<PlaceId?>(null)
    private val available = dataSource !== UnavailablePlaceSearchDataSource

    override val state: StateFlow<PlaceSearchUi> = combine(query, coordinator.state, saving, message, created) { q, s, busy, m, c ->
        PlaceSearchUi(q, s, available, busy, m, c)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlaceSearchUi("", PlaceSearchState.Idle, available, false, null, null))

    override fun onQueryChanged(text: String) {
        query.value = text
        coordinator.onQueryChanged(text, biasNear = location.current().coordinate)
    }

    override fun select(result: PlaceSearchResult) {
        coordinator.select(result)
    }

    override fun clearSelection() {
        // The session ended with the details request; typing again starts a fresh one.
        coordinator.cancel()
        query.value = ""
    }

    override fun save(name: String, kind: PlaceKind) {
        val details = (coordinator.state.value as? PlaceSearchState.Selected)?.details ?: return
        val me = subject.value ?: return
        if (saving.value) return
        saving.value = true
        viewModelScope.launch {
            val outcome = service.create(me, name, details.coordinate, details.formattedAddress, kind, details.ref)
            saving.value = false
            when (outcome) {
                is PlaceOutcome.Ok -> { message.value = PlaceMessage.Success(res(R.string.places_vm_saved)); created.value = outcome.value.id; coordinator.cancel(); query.value = "" }
                is PlaceOutcome.Err -> message.value = PlaceMessage.Failure(PlaceCopy.error(outcome.error))
            }
        }
    }

    override fun cancel() {
        coordinator.cancel()
        query.value = ""
    }

    override fun clearMessage() {
        message.value = null
    }

    override fun consumeCreated() {
        created.value = null
    }
}
