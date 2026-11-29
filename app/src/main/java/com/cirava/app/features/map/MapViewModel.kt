package com.cirava.app.features.map

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import com.cirava.app.data.location.cloud.BackendEndpoint
import com.cirava.app.data.location.cloud.LocationCloudService
import com.cirava.app.data.location.cloud.RemoteLocationRepository
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.cloud.distanceMetersTo
import com.cirava.app.domain.map.CameraMode
import com.cirava.app.domain.map.MapConfiguration
import com.cirava.app.domain.map.MapViewport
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
 * Wires the sources that already know the truth into [MapStateAssembler]: the Phase 5
 * location presenter for this device, the place repository (filtered by visibility),
 * the Phase 12 member-location cache (server-decided, per circle), the circles the
 * person is in, and what this device is publishing. Nothing here decides freshness,
 * accuracy or authorization — it only holds the person's choices (scope, camera,
 * selection, a pending pick) and assembles what was decided.
 *
 * The ViewModel outlives the screen (it is scoped to the app's activity), so scope and
 * camera survive navigating away and back; the canvas itself is recreated, which is
 * why [mapLoaded] is reported by the screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MapViewModel @Inject constructor(
    identity: IdentityRepository,
    private val configuration: MapConfiguration,
    private val location: OwnLocationPresenter,
    private val placeRepository: PlaceRepository,
    private val placeService: PlaceService,
    members: MemberLocationSource,
    private val remote: RemoteLocationRepository,
    private val cloud: LocationCloudService,
    circles: CircleRepository,
    backend: BackendEndpoint,
    addressResolver: com.cirava.app.data.place.address.AddressResolver = com.cirava.app.data.place.address.AddressResolver.None
) : ViewModel(), MapHost {
    private val addressBook = com.cirava.app.data.place.address.AddressBook(addressResolver)
    private val addressFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    override val addresses: StateFlow<Map<String, String>> = addressFlow.asStateFlow()

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val cameraMode = MutableStateFlow<CameraMode>(CameraMode.Follow)
    private val scope = MutableStateFlow<MapScope>(MapScope.Everyone)
    private val loaded = MutableStateFlow(false)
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

    private val memberLocations = subject
        .flatMapLatest { account -> if (account == null) flowOf(emptyList()) else members.observe(account) }
    private val myCircles = subject
        .flatMapLatest { account -> if (account == null) flowOf(emptyList()) else circles.observeCirclesFor(account) }

    private val hasBackend = backend.baseUrl != null

    override val state: StateFlow<MapScreenState> = combine(
        combine(subject, location.presentation, places, memberLocations, myCircles) { s, own, p, m, c -> Sources(s, own, p, m, c) },
        combine(remote.observeAll(), cloud.publicationState, placeRepository.status) { data, pub, status -> Triple(data, pub, status) },
        combine(scope, cameraMode, loaded) { sc, cam, l -> Triple(sc, cam, l) },
        combine(selectedId, pickTarget) { sel, pick -> sel to pick }
    ) { src, (data, publication, storeStatus), (sc, cam, l), (sel, pick) ->
        MapStateAssembler.assemble(
            MapStateAssembler.Inputs(
                subject = src.subject,
                availability = configuration.availability(),
                storeStatus = storeStatus,
                own = src.own,
                publication = publication,
                hasBackend = hasBackend,
                places = src.places,
                members = src.members,
                circles = src.circles,
                circleData = data,
                scope = sc,
                cameraMode = cam,
                mapLoaded = l,
                selectedMarkerId = sel,
                pickTarget = pick
            )
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        MapStateAssembler.assemble(
            MapStateAssembler.Inputs(
                subject = null, availability = configuration.availability(), storeStatus = placeRepository.status.value,
                own = location.current(), publication = cloud.publicationState.value, hasBackend = hasBackend,
                places = emptyList(), members = emptyList(), circles = emptyList(), circleData = emptyMap(),
                scope = MapScope.Everyone, cameraMode = CameraMode.Follow, mapLoaded = false, selectedMarkerId = null, pickTarget = null
            )
        )
    )

    private class Sources(
        val subject: AccountId?,
        val own: com.cirava.app.domain.location.LocationPresentationModel,
        val places: List<Place>,
        val members: List<com.cirava.app.domain.map.MemberLocation>,
        val circles: List<com.cirava.app.domain.circle.Circle>
    )

    override fun onUserMovedCamera(viewport: MapViewport) {
        cameraMode.value = CameraMode.Manual(viewport)
    }

    override fun recenter() {
        cameraMode.value = CameraMode.Follow
    }

    override fun showEveryone() {
        cameraMode.value = CameraMode.FitAll
    }

    // Addresses for the people drawn, looked up only when who or where changes, one place at a time (2026-11-29).
    override suspend fun history(account: AccountId): com.cirava.app.domain.map.PersonHistory {
        val unavailable = com.cirava.app.domain.map.PersonHistory.Unavailable
        // The circle this viewer sees them in: the map's own scope first, else any circle where they are drawn.
        val data = remote.state.value
        val circle = (scope.value as? MapScope.Circle)?.id?.takeIf { data[it]?.visible?.containsKey(account) == true }
            ?: data.values.firstOrNull { it.visible.containsKey(account) }?.circleId ?: return unavailable
        val body = (cloud.history(circle, account) as? com.cirava.app.domain.identity.AccountOutcome.Ok)?.value ?: return unavailable
        val trail = body.points.map { com.cirava.app.domain.map.TrailPoint(it.capturedAt, Coordinate(it.latitude, it.longitude), it.precision == "Approximate") }
        val savedPlaces = state.value.markers.filter { it.kind == com.cirava.app.domain.map.MarkerKind.Place }
        val stays = com.cirava.app.domain.map.Visits.stays(trail).map { s ->
            // A saved place only for a precise stop, as on the person's header.
            val place = if (s.approximate) null else savedPlaces
                .map { it to it.coordinate.distanceMetersTo(s.center) }
                .filter { it.second <= AT_PLACE_METERS }.minByOrNull { it.second }?.first
            com.cirava.app.domain.map.LabeledStay(s, place?.label, if (place == null) addressBook.describe(s.center, s.approximate) else null)
        }
        return com.cirava.app.domain.map.PersonHistory.Loaded(body.since, stays)
    }

    private val addressJob = viewModelScope.launch {
        state.map { s ->
            s.markers.filter { it.kind == com.cirava.app.domain.map.MarkerKind.Member }
                .map { Triple(it.id, it.coordinate, it.accuracyMode == com.cirava.app.domain.location.LocationAccuracyMode.Approximate) }
        }.distinctUntilChanged().collectLatest { people ->
            val next = HashMap<String, String>()
            for ((id, at, approximate) in people) addressBook.describe(at, approximate)?.let { next[id] = it }
            addressFlow.value = next
        }
    }

    override fun focus(markerId: String) {
        selectedId.value = markerId
        cameraMode.value = CameraMode.Focus(markerId)
    }

    override fun select(markerId: String?) {
        selectedId.value = markerId
    }

    override fun setScope(scope: MapScope) {
        this.scope.value = scope
        // A new scope is a new picture; frame it unless the person is mid-exploration.
        if (cameraMode.value !is CameraMode.Manual) cameraMode.value = CameraMode.FitAll
    }

    override fun mapLoaded(loaded: Boolean) {
        this.loaded.value = loaded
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
