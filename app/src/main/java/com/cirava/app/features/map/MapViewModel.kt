package com.cirava.app.features.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.map.MapConfiguration
import com.cirava.app.domain.map.MapPresenter
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MemberLocation
import com.cirava.app.domain.map.MemberLocationSource
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceOutcome
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.PlaceService
import com.cirava.app.features.location.OwnLocationPresenter
import com.cirava.app.features.place.PlaceCopy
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

/**
 * Composes the map's state from the sources that already know the truth: the Phase 5
 * location presenter for this device, the place repository (filtered by visibility), and
 * the member-location source (filtered by the evaluator's decision). Nothing here
 * decides freshness, accuracy or authorization — it only assembles what was decided.
 *
 * Camera: the viewport follows the person's position until they move the map
 * themselves; then it stays where they put it until they ask to recenter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MapViewModel @Inject constructor(
    identity: IdentityRepository,
    private val configuration: MapConfiguration,
    private val location: OwnLocationPresenter,
    private val placeRepository: PlaceRepository,
    private val placeService: PlaceService,
    members: MemberLocationSource
) : ViewModel(), MapHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val manualViewport = MutableStateFlow<MapViewport?>(null)
    private val selectedId = MutableStateFlow<String?>(null)
    private val pickTarget = MutableStateFlow<PickTarget?>(null)
    private val eventFlow = MutableStateFlow<MapEvent?>(null)
    override val event: StateFlow<MapEvent?> = eventFlow.asStateFlow()

    private val places: StateFlow<List<Place>> = subject
        .flatMapLatest { account ->
            if (account == null) flowOf(emptyList())
            else placeRepository.observePlacesFor(account).map { placeService.visibleTo(account, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val memberLocations: StateFlow<List<MemberLocation>> = subject
        .flatMapLatest { account -> if (account == null) flowOf(emptyList()) else members.observe(account) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    override val state: StateFlow<MapScreenState> = combine(
        combine(location.presentation, places, memberLocations) { own, p, m -> Triple(own, p, m) },
        combine(manualViewport, selectedId, pickTarget) { v, s, t -> Triple(v, s, t) },
        placeRepository.status
    ) { (own, visiblePlaces, visibleMembers), (manual, selected, target), storeStatus ->
        val markers = MapPresenter.markers(own, visiblePlaces, visibleMembers)
        MapScreenState(
            availability = configuration.availability(),
            storeStatus = storeStatus,
            own = own,
            markers = markers,
            viewport = manual ?: MapPresenter.initialViewport(own, visiblePlaces),
            followsUser = manual == null,
            selectedMarkerId = selected?.takeIf { id -> markers.any { it.id == id } },
            pickTarget = target
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        MapScreenState(
            availability = configuration.availability(),
            storeStatus = placeRepository.status.value,
            own = location.current(),
            markers = emptyList(),
            viewport = MapViewport.World,
            followsUser = true,
            selectedMarkerId = null,
            pickTarget = null
        )
    )

    override fun onUserMovedCamera(viewport: MapViewport) {
        manualViewport.value = viewport
    }

    override fun recenter() {
        manualViewport.value = null
    }

    override fun select(markerId: String?) {
        selectedId.value = markerId
    }

    override fun beginMove(placeId: PlaceId, placeName: String) {
        pickTarget.value = PickTarget(placeId, placeName)
    }

    override fun cancelPick() {
        pickTarget.value = null
    }

    override fun pick(coordinate: Coordinate) {
        val target = pickTarget.value
        if (target == null) {
            eventFlow.value = MapEvent.CreatePlaceAt(coordinate)
            return
        }
        val me = subject.value ?: return
        viewModelScope.launch {
            when (val outcome = placeService.move(me, target.placeId, coordinate)) {
                is PlaceOutcome.Ok -> {
                    pickTarget.value = null
                    eventFlow.value = MapEvent.PlaceMoved(target.placeId)
                }
                is PlaceOutcome.Err -> eventFlow.value = MapEvent.Failed(PlaceCopy.error(outcome.error))
            }
        }
    }

    override fun consumeEvent() {
        eventFlow.value = null
    }
}
