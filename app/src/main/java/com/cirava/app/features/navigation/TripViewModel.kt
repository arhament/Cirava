package com.cirava.app.features.navigation

import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.data.location.DeviceLocationRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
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
import com.cirava.app.domain.navigation.TripSharePublisher
import com.cirava.app.domain.navigation.TripSharingGateway
import com.cirava.app.domain.navigation.TripSnapshot
import com.cirava.app.domain.navigation.TripState
import com.cirava.app.domain.navigation.TripProgressCalculator
import com.cirava.app.domain.safety.RouteDeviationPolicy
import com.cirava.app.domain.safety.SafetyOutcome
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetyWatch
import com.cirava.app.domain.safety.TripWatchPolicy
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.features.safety.SafetyCopy
import java.time.Duration
import com.cirava.app.domain.navigation.UnavailableTripSharingGateway
import com.cirava.app.domain.navigation.UnavailableRoutePlanningGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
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
    private val sharing: TripSharingGateway,
    private val circles: CircleRepository,
    private val clock: Clock,
    /** Arrival-watching check-ins (Phase 18). The same service the Safety screens use: one owner. */
    private val safety: SafetyService
) : ViewModel(), TripHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val snapshots = MutableStateFlow(TripSnapshot(trip = null))
    private val messages = MutableStateFlow<UiText?>(null)
    private val routingAvailable = gateway !== UnavailableRoutePlanningGateway

    /**
     * The server said it has no route provider (production has no Routes key, 2026-11-23). Learned
     * once, so the in-app trip stops being offered instead of failing on every tap; directions still
     * work through the phone's maps app.
     */
    private val routingUnconfigured = MutableStateFlow(false)
    private val sharingAvailable = sharing !== UnavailableTripSharingGateway

    /** Who is following this trip, and everything Cirava does about it. Empty until the person chooses. */
    private val publisher = TripSharePublisher(sharing)

    /** The publisher's state, mirrored into flows so the surface recomposes when it changes. */
    private val chosen = MutableStateFlow<Set<CircleId>>(emptySet())
    private val shared = MutableStateFlow<Set<CircleId>>(emptySet())

    private val myCircles: StateFlow<List<Circle>> = subject.filterNotNull()
        .flatMapLatest { circles.observeCirclesFor(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The one place that asks the engine for trip-grade collection, and gives it back. */
    private val effects = object : TripEffects {
        override suspend fun setCollecting(active: Boolean) {
            engine.requestMode(DEMAND, if (active) CollectionMode.ContinuousSharing else CollectionMode.Idle)
        }

        /**
         * The few events worth telling anyone about. A start opens the shares the person chose;
         * everything after is a progress report on the same trip. An end withdraws the shares on
         * the server, so a viewer's screen closes rather than freezing on a last ETA.
         */
        override suspend fun publish(event: TripEvent, trip: Trip, eta: EtaSnapshot?) {
            pending.value = event
            endWatch(event)
            if (!sharingAvailable) return
            complain(publisher.onEvent(event, trip, eta, snapshots.value.progress))
        }
    }

    /** Mirrors the publisher into the flows the surface reads, and words any complaint. */
    private fun complain(complaint: TripSharePublisher.Complaint?) {
        chosen.value = publisher.audience
        shared.value = publisher.sharedWith
        messages.value = when (complaint) {
            TripSharePublisher.Complaint.ShareFailed -> GuidanceCopy.SHARING_FAILED
            TripSharePublisher.Complaint.RevokeFailed -> GuidanceCopy.REVOKE_FAILED
            null -> messages.value
        }
    }

    /** The last meaningful event, for the surface to word. Not a log: no coordinate, no polyline. */
    private val pending = MutableStateFlow<TripEvent?>(null)

    private val controller = TripController(gateway, effects, clock)

    private val audienceOptions: StateFlow<List<TripAudienceOption>> = combine(myCircles, chosen) { all, picked ->
        all.filter { CircleLifecyclePolicy.isActive(it, clock.instant()) }
            .map { TripAudienceOption(it.id, it.displayName, it.id in picked) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The check-in watching this trip, while there is one. */
    private val watched = MutableStateFlow<SafetySession?>(null)

    private val watchState: StateFlow<TripWatchState> = combine(snapshots, shared, watched, myCircles) { snapshot, live, session, mine ->
        val running = snapshot.trip?.state?.let { it == TripState.Started || it == TripState.Active || it == TripState.Arriving } == true
        fun name(id: CircleId): UiText = mine.firstOrNull { it.id == id }?.displayName?.raw() ?: res(R.string.trip_vm_your_circle)
        when {
            !sharingAvailable || !safety.remoteDeliveryAvailable || !running -> TripWatchState.NotOffered
            session != null -> TripWatchState.Watching(name(session.audience), session.expectedUntil)
            live.isEmpty() -> TripWatchState.NeedsSharing
            else -> TripWatchState.Offer(name(live.first()))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TripWatchState.NotOffered)

    override val state: StateFlow<TripUi> = combine(snapshots, navigation.status, messages, audienceOptions, shared, watchState, routingUnconfigured) { values ->
        @Suppress("UNCHECKED_CAST")
        TripUi(
            snapshot = values[0] as TripSnapshot, guidance = values[1] as GuidanceStatus,
            routingAvailable = routingAvailable && !(values[6] as Boolean),
            message = values[2] as UiText?,
            audience = if (sharingAvailable) values[3] as List<TripAudienceOption> else emptyList(),
            sharing = (values[4] as Set<*>).isNotEmpty(),
            watch = values[5] as TripWatchState
        )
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
                checkDeviation(sample)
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
            val planned = controller.plan(me, origin, destination, mode)
            if (planned.error == com.cirava.app.domain.navigation.RouteError.NotConfigured) routingUnconfigured.value = true
            snapshots.value = planned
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

    /**
     * Before the trip starts this only records the choice. Once it is running, unchoosing a circle
     * withdraws it on the server straight away — a person who stops sharing has stopped sharing,
     * not scheduled it — and choosing one opens a share for the trip already under way.
     */
    override fun toggleAudience(circleId: CircleId) {
        if (!sharingAvailable) return
        viewModelScope.launch {
            complain(publisher.toggle(circleId, snapshots.value.trip))
            // Shared with nobody, the trip's progress no longer reaches the server, so its arrival
            // could not end the check-in and a good journey would be reported as missed.
            val session = watched.value
            if (session != null && shared.value.isEmpty()) {
                subject.value?.let { safety.cancel(it, session.id) }
                watched.value = null
                messages.value = GuidanceCopy.WATCH_ENDED_UNSHARED
            }
        }
    }

    /** The route when the watch began, and how far from it the person is (docs/adr/0047). */
    private var reference: List<Coordinate> = emptyList()
    private var deviation: RouteDeviationPolicy.State = RouteDeviationPolicy.State.OnRoute

    /**
     * Compares each fix to the reference route while a watch is running. Only the fact leaves the
     * phone -- an alert naming the session -- never the position or the route.
     */
    private fun checkDeviation(sample: com.cirava.app.domain.location.LocationSample) {
        val session = watched.value ?: return
        val me = subject.value ?: return
        if (reference.size < 2) return
        val offRoute = TripProgressCalculator.progress(sample.coordinate, reference)?.offRouteMeters ?: return
        // No accuracy reported is treated as too coarse to count, never as perfect.
        val accuracy = sample.accuracyMeters?.toDouble() ?: Double.MAX_VALUE
        val step = RouteDeviationPolicy.InitialDefaults.next(deviation, offRoute.toDouble(), accuracy, sample.capturedAt)
        deviation = step.state
        if (step.raise) viewModelScope.launch {
            if (safety.raiseDeviation(me, session.id) is SafetyOutcome.Ok) messages.value = GuidanceCopy.DEVIATED
        }
    }

    override fun watchArrival() {
        val me = subject.value ?: return
        val snapshot = snapshots.value
        val trip = snapshot.trip ?: return
        val circle = shared.value.firstOrNull() ?: return
        if (watched.value != null) return
        viewModelScope.launch {
            val now = clock.instant()
            val until = TripWatchPolicy.expectedUntil(now, snapshot.eta?.arrivalAt)
            val outcome = safety.start(
                me, circle, SafetySessionKind.Journey(TripWatchPolicy.label(trip.destination.label)), null,
                Duration.between(now, until), SafetyWatch.Trip(trip.id.value)
            )
            when (outcome) {
                is SafetyOutcome.Ok -> {
                    watched.value = outcome.value
                    // The route as it is *now* is the reference for the whole watch: later reroutes
                    // move the trip's route, never this (docs/adr/0047).
                    reference = routeShape.ifEmpty { decode() }
                    deviation = RouteDeviationPolicy.State.OnRoute
                    messages.value = GuidanceCopy.WATCHING
                }
                is SafetyOutcome.Err -> messages.value = SafetyCopy.error(outcome.error)
            }
        }
    }

    /**
     * The trip ended, one way or the other. Arriving completes the check-in here as well as on the
     * server (it ends there by the trip's own progress; here so an offline phone agrees at once).
     * Cancelling the trip cancels the check-in: a person who abandons a journey must not be reported
     * as having failed to arrive.
     */
    private suspend fun endWatch(event: TripEvent) {
        val session = watched.value ?: return
        val me = subject.value ?: return
        when (event) {
            TripEvent.Arriving, TripEvent.Completed -> safety.complete(me, session.id)
            TripEvent.Cancelled -> safety.cancel(me, session.id)
            else -> return
        }
        watched.value = null
    }

    override fun clear() {
        viewModelScope.launch {
            watched.value?.let { session -> subject.value?.let { safety.cancel(it, session.id) } }
            watched.value = null
            navigation.stop()
            snapshots.value = controller.clear()
            routeShape = emptyList()
            // The next trip starts from nobody: an audience is chosen per trip, never inherited.
            publisher.reset()
            complain(null)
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
    }

    private companion object {
        /** The engine's named demand for an active trip; the map uses "screen", the cloud uses "cloud". */
        const val DEMAND = "trip"
    }
}
