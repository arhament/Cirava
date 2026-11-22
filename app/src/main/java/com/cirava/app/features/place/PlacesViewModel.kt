package com.cirava.app.features.place

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceOutcome
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.domain.place.PlaceStoreStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlacesViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: PlaceRepository,
    private val service: PlaceService
) : ViewModel(), PlacesHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val visible: StateFlow<List<Place>> = subject
        .flatMapLatest { account ->
            if (account == null) flowOf(emptyList())
            else repository.observePlacesFor(account).map { service.visibleTo(account, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override val list: StateFlow<PlacesListState> = combine(repository.status, visible) { status, places ->
        PlacesListState(status, places)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlacesListState(PlaceStoreStatus.Loading, emptyList()))

    private val selected = MutableStateFlow<PlaceId?>(null)
    override val detail: StateFlow<Place?> = combine(selected, visible) { id, places -> places.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val messageFlow = MutableStateFlow<PlaceMessage?>(null)
    override val message: StateFlow<PlaceMessage?> = messageFlow.asStateFlow()

    private val createdFlow = MutableStateFlow<PlaceId?>(null)
    override val created: StateFlow<PlaceId?> = createdFlow.asStateFlow()

    override fun select(id: PlaceId?) {
        selected.value = id
    }

    override fun clearMessage() {
        messageFlow.value = null
    }

    override fun consumeCreated() {
        createdFlow.value = null
    }

    override fun create(name: String, coordinate: Coordinate, kind: PlaceKind) = act(res(R.string.places_vm_saved)) { me ->
        service.create(me, name, coordinate, kind = kind).also { if (it is PlaceOutcome.Ok) createdFlow.value = it.value.id }
    }

    override fun rename(id: PlaceId, name: String) = act(res(R.string.places_vm_renamed)) { me -> service.rename(me, id, name) }
    override fun setKind(id: PlaceId, kind: PlaceKind) = act(res(R.string.places_vm_updated)) { me -> service.setKind(me, id, kind) }
    override fun delete(id: PlaceId) = act(res(R.string.places_vm_deleted)) { me -> service.delete(me, id) }

    override fun resetStore() {
        viewModelScope.launch {
            repository.reset()
            messageFlow.value = PlaceMessage.Success(res(R.string.places_vm_cleared))
        }
    }

    private fun act(successText: UiText, operation: suspend (AccountId) -> PlaceOutcome<*>) {
        viewModelScope.launch {
            val me = subject.value ?: return@launch
            messageFlow.value = when (val outcome = operation(me)) {
                is PlaceOutcome.Ok -> PlaceMessage.Success(successText)
                is PlaceOutcome.Err -> PlaceMessage.Failure(PlaceCopy.error(outcome.error))
            }
        }
    }
}
