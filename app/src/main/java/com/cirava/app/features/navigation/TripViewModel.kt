package com.cirava.app.features.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.NavigationBoundary
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.Polyline
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.RoutePlanningGateway
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.Trip
import com.cirava.app.domain.navigation.TripController
import com.cirava.app.domain.navigation.TripEffects
import com.cirava.app.domain.navigation.TripEvent
import com.cirava.app.domain.navigation.TripSnapshot
import com.cirava.app.domain.navigation.UnavailableRoutePlanningGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import javax.inject.Inject

/**
 * Drives a trip: plans through Cirava's backend, consumes the location the existing
 * engine already produces, and hands guidance to the navigation boundary
 * (docs/adr/0043).
 *
 * Collection is a **named demand** on the shared engine — the same mechanism the map and
 * the location cloud use — so a trip never starts a second service or a second listener.
 * The demand is taken when the person starts the journey and released the moment it ends.
 */
@HiltViewModel
class TripViewModel @Inject constructor(
    identity: IdentityRepository,
    private val gateway: RoutePlanningGateway,
    private val navigation: NavigationBoundary,
    private val engine: DeviceLocationRepository,
    private val clock: Clock
) : ViewModel(), TripHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val snapshots = MutableStateFlow(TripSnapshot(trip = null))
    private val messages = MutableStateFlow<String?>(null)
    private val routingAvailable = gateway !== UnavailableRoutePlanningGateway

    /** The one place that asks the engine for trip-grade collection, and gives it back. */
    private val effects = object : TripEffects {
        override suspend fun setCollecting(active: Boolean) {
            engine.requestMode(DEMAND, if (active) CollectionMode.ContinuousSharing else CollectionMode.Idle)
        }

        override suspend fun publish(event: TripEvent, trip: Trip, eta: EtaSnapshot?) {
            // Phase 14 checkpoint E gives these events recipients. Until a trip is shared
            // there is nobody to tell, and nothing is sent.
            pending.value = event
        }
    }

    /** The last meaningful event, for the surface to word. Not a log: no coordinate, no polyline. */
    private val pending = MutableStateFlow<TripEvent?>(null)

    private val controller = TripController(gateway, effects, clock)

    override val state: StateFlow<TripUi> = combine(snapshots, navigation.status, messages) { snapshot, guidance, message ->
        TripUi(snapshot = snapshot, guidance = guidance, routingAvailable = routingAvailable, message = message)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        TripUi(TripSnapshot(trip = null), navigation.status.value, routingAvailable)
    )

    override var routeShape: List<Coordinate> = emptyList()
        private set

    init {
        // Every fix the engine already produces, offered to the trip. No new listener.
        viewModelScope.launch {
            engine.state.map { it.latest }.filterNotNull().distinctUntilChanged().collect { sample ->
                if (snapshots.value.isLive) snapshots.value = controller.onLocation(sample)
            }
        }
        viewModelScope.launch { navigation.refreshAvailability() }
        // The navigator's arrival is another witness to the same fact; the trip decides.
        viewModelScope.launch {
            navigation.arrivals.collect { if (it.isFinal) snapshots.value = controller.current }
        }
    }

    override fun plan(destination: NavigationDestination, mode: TravelMode) {
        val me = subject.value ?: return
        // A route needs a real origin. Without a fix Cirava says so rather than routing
        // from a placeholder coordinate, which would be a fabricated journey.
        val origin = engine.state.value.latest?.coordinate
        if (origin == null) {
            messages.value = GuidanceCopy.NO_POSITION
            return
        }
        viewModelScope.launch {
            snapshots.value = controller.plan(me, origin, destination, mode)
            routeShape = decode()
        }
    }

    override fun choose(routeId: RouteId) {
        snapshots.value = controller.choose(routeId)
        routeShape = decode()
    }

    override fun start() {
        viewModelScope.launch {
            snapshots.value = controller.start()
        }
    }

    override fun startGuidance() {
        val trip = snapshots.value.trip ?: return
        viewModelScope.launch {
            val status = navigation.start(trip.destination, trip.route.mode)
            messages.value = GuidanceCopy.unavailable(status)
        }
    }

    override fun stopGuidance() {
        viewModelScope.launch { navigation.stop() }
    }

    override fun cancel() {
        viewModelScope.launch {
            navigation.stop()
            snapshots.value = controller.cancel()
        }
    }

    override fun clear() {
        viewModelScope.launch {
            navigation.stop()
            snapshots.value = controller.clear()
            routeShape = emptyList()
        }
    }

    override fun clearMessage() {
        messages.value = null
    }

    private fun decode(): List<Coordinate> =
        snapshots.value.trip?.route?.polyline?.let { runCatching { Polyline.decode(it) }.getOrDefault(emptyList()) } ?: emptyList()

    override fun onCleared() {
        // A trip that outlives its screen must not keep the engine awake.
        engine.requestMode(DEMAND, CollectionMode.Idle)
        super.onCleared()
    }

    private companion object {
        /** The engine's named demand for an active trip; the map uses "screen", the cloud uses "cloud". */
        const val DEMAND = "trip"
    }
}
