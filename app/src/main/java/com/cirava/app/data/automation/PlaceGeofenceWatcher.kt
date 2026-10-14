package com.cirava.app.data.automation

import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.place.PlaceGeofence
import com.cirava.app.domain.place.PlaceGeofencePolicy
import com.cirava.app.domain.place.PlaceOccupancy
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Drives [PlaceGeofence] from the location stream this app already has.
 *
 * ### Why it reads the existing stream
 *
 * Cirava has one location engine with a sampling policy that was measured (condition C of the Phase
 * 17 battery gate: about 0.5 mAh/h above idle, with the GNSS radio awake 12.5 s in twelve minutes).
 * Registering platform geofences, or opening a second collector, would be a second location system —
 * the thing the architecture forbids — and would cost again what the first already costs. This reads
 * fixes that were going to arrive anyway and does arithmetic on them.
 *
 * ### What it publishes
 *
 * A [PlaceTransition] per crossing, and nothing else. No coordinate leaves here: the transition names
 * the place by id, which is what lets a rule mean "when Mum gets home" without the server ever
 * holding where home is.
 *
 * ### What it deliberately does not do
 *
 * It does not persist occupancy across process death. A cold start therefore adopts its first state
 * silently — `PlaceGeofence.step` produces no transition on first sight — and the first crossing it
 * reports is one it actually witnessed. Persisting the map would let a phone that was killed at home
 * and launched at work announce a departure it never saw, which is worse than a missed one: a person
 * reading "Dad left home" cannot tell it was reconstructed.
 */
@Singleton
class PlaceGeofenceWatcher(
    private val identity: IdentityRepository,
    private val places: PlaceRepository,
    private val clock: Clock,
    /**
     * Not injected. Hilt does not read Kotlin default arguments, so an `@Inject` constructor with a
     * defaulted policy asks the graph for a `PlaceGeofencePolicy` nothing provides — the build failed
     * exactly that way. A test passes its own; the app always wants the measured defaults.
     */
    private val policy: PlaceGeofencePolicy = PlaceGeofencePolicy.InitialDefaults
) {
    @Inject
    constructor(identity: IdentityRepository, places: PlaceRepository, clock: Clock) :
        this(identity, places, clock, PlaceGeofencePolicy.InitialDefaults)

    /**
     * Replay of one, so the fact publisher started a moment later still sees the latest crossing;
     * `tryEmit` so a slow collector can never stall the location loop. Both for the reason
     * `LocationCloudService.activityTransitions` gives: a missed transition costs an automation, and
     * a stalled location loop costs the person their live position.
     */
    private val crossings = MutableSharedFlow<PlaceTransition>(replay = 1, extraBufferCapacity = 16)
    val transitions: Flow<PlaceTransition> = crossings.asSharedFlow()

    private var occupancy: Map<PlaceId, PlaceOccupancy> = emptyMap()

    /** Current occupancy, for a surface that wants to show it. Never implies freshness on its own. */
    val known: Map<PlaceId, PlaceOccupancy> get() = occupancy

    /**
     * Offers one engine state to the evaluator. Called from the location loop; cheap enough to call
     * per sample, and silent when nothing crossed.
     */
    suspend fun onLocation(state: OwnLocationState) {
        val sample = state.latest ?: return
        // A last-known position is not an observation of where the phone is now. Treating one as a
        // fix would announce arrivals at whatever the phone last remembered.
        if (state.latestIsLastKnown) return
        val me = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return

        val mine = places.observePlacesFor(me).first()
        if (mine.isEmpty()) {
            occupancy = emptyMap()
            return
        }
        val step = PlaceGeofence.step(
            places = mine,
            at = sample.coordinate,
            accuracyMeters = sample.accuracyMeters ?: Float.MAX_VALUE,
            now = clock.instant(),
            previous = occupancy,
            policy = policy
        )
        occupancy = step.occupancy
        for (crossing in step.transitions) {
            crossings.tryEmit(
                PlaceTransition(
                    placeId = crossing.placeId.value,
                    kind = if (crossing.entered) PlaceTransition.Kind.Entered else PlaceTransition.Kind.Left,
                    at = crossing.at
                )
            )
        }
    }

    /** Collects an engine state flow for as long as the caller's scope lives. */
    suspend fun follow(states: StateFlow<OwnLocationState>) {
        states.collect { onLocation(it) }
    }
}
