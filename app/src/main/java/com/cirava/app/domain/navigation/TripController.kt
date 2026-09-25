package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationSample
import java.time.Clock
import java.time.Instant

/**
 * Everything a trip surface shows, derived rather than stored.
 */
data class TripSnapshot(
    val trip: Trip?,
    val progress: TripProgress? = null,
    val eta: EtaSnapshot? = null,
    val arrival: ArrivalAssessment = ArrivalAssessment(),
    /** The alternatives the last planning returned, so the person can still switch. */
    val routes: RoutePlanSet? = null,
    val planning: Boolean = false,
    val error: RouteError? = null
) {
    val isLive: Boolean get() = trip?.state?.isLive == true
}

/** What the controller wants done outside itself, so it stays pure and testable. */
interface TripEffects {
    /** Ask the location engine for trip-grade collection, or release it. Never a second service. */
    suspend fun setCollecting(active: Boolean)

    /** Tell the people the person shared with. No-op until sharing is on. */
    suspend fun publish(event: TripEvent, trip: Trip, eta: EtaSnapshot?)
}

/** The meaningful changes worth telling anyone about. Deliberately few: no per-fix chatter. */
enum class TripEvent {
    Started,
    EtaUpdated,
    Rerouted,
    Arriving,
    Completed,
    Cancelled
}

/**
 * The trip, from planning to arrival — the one place the Phase 14 policies meet real
 * location (docs/adr/0043).
 *
 * What it does *not* do is as important as what it does:
 *
 * - It never asks for a route on a location update. A reroute happens only when
 *   [ReroutePolicy] says so, which needs a persistent deviation, a lapsed cooldown and
 *   an unspent per-trip budget.
 * - It never starts its own location collection: it asks the existing engine for a named
 *   demand through [TripEffects], the same mechanism the map and the location cloud use.
 * - It never claims arrival from proximity alone; [ArrivalPolicy] decides, with
 *   hysteresis, and an arrival is reported once.
 * - It never publishes a coordinate. Trip events carry state and, where shared, an ETA.
 *
 * Time comes from a [Clock] and every input is passed in, so a whole journey is a unit
 * test.
 */
class TripController(
    private val gateway: RoutePlanningGateway,
    private val effects: TripEffects,
    private val clock: Clock,
    private val reroutePolicy: ReroutePolicy = ReroutePolicy.InitialDefaults
) {
    private var snapshot = TripSnapshot(trip = null)
    private var offRouteSince: Instant? = null
    private var shape: List<Coordinate> = emptyList()
    private var arrivalPolicy: ArrivalPolicy = ArrivalPolicy.Driving
    private var lastEtaPublishedAt: Instant? = null

    val current: TripSnapshot get() = snapshot

    /** Plans a route without starting anything. The person sees it and decides. */
    suspend fun plan(
        subject: AccountId,
        origin: Coordinate,
        destination: NavigationDestination,
        mode: TravelMode = TravelMode.Drive,
        wantAlternatives: Boolean = true
    ): TripSnapshot {
        snapshot = snapshot.copy(planning = true, error = null)
        val outcome = gateway.plan(RouteRequest(origin, destination, mode, wantAlternatives))
        snapshot = when (outcome) {
            is RouteOutcome.Err -> snapshot.copy(planning = false, error = outcome.error)
            is RouteOutcome.Ok -> {
                val now = clock.instant()
                val route = outcome.routes.primary
                shape = runCatching { route.shape() }.getOrDefault(emptyList())
                arrivalPolicy = ArrivalPolicy.forMode(mode)
                TripSnapshot(
                    trip = Trip(
                        id = TripId(java.util.UUID.randomUUID().toString()),
                        subject = subject,
                        destination = destination,
                        route = route,
                        plannedAt = now
                    ),
                    routes = outcome.routes,
                    eta = Eta.fromPlan(route, now),
                    planning = false
                )
            }
        }
        return snapshot
    }

    /** Switches the plan to one of the alternatives before departure. Costs nothing: it was already paid for. */
    fun choose(routeId: RouteId): TripSnapshot {
        val trip = snapshot.trip ?: return snapshot
        val routes = snapshot.routes?.withPrimary(routeId) ?: return snapshot
        if (trip.state != TripState.Planned) return snapshot
        val chosen = routes.primary
        shape = runCatching { chosen.shape() }.getOrDefault(emptyList())
        snapshot = snapshot.copy(
            trip = trip.copy(route = chosen, routeComputedAt = chosen.computedAt),
            routes = routes,
            eta = Eta.fromPlan(chosen, clock.instant())
        )
        return snapshot
    }

    /** The person starts the journey. Collection begins here, by their action, and not before. */
    suspend fun start(): TripSnapshot {
        val trip = snapshot.trip ?: return snapshot
        val started = trip.transitionTo(TripState.Started, clock.instant()) ?: return snapshot
        snapshot = snapshot.copy(trip = started)
        effects.setCollecting(true)
        effects.publish(TripEvent.Started, started, snapshot.eta)
        return snapshot
    }

    /**
     * A new fix. This is the hot path, and it deliberately spends nothing: progress and
     * ETA are computed on the device, and a reroute is only *requested* when the policy
     * allows it.
     */
    suspend fun onLocation(sample: LocationSample): TripSnapshot {
        val trip = snapshot.trip?.takeIf { it.state.isLive } ?: return snapshot
        val now = clock.instant()
        val progress = TripProgressCalculator.progress(sample.coordinate, shape, after = snapshot.progress?.metresTravelled ?: 0)
            ?: return snapshot

        var next = trip
        // The first usable fix moves a Started trip into Active.
        if (next.state == TripState.Started) next = next.transitionTo(TripState.Active, now) ?: next

        val assessment = arrivalPolicy.assess(
            previous = snapshot.arrival,
            destination = trip.destination.coordinate,
            evidence = ArrivalEvidence(sample.coordinate, sample.accuracyMeters, sample.capturedAt, stationary = sample.speedMps?.let { it < 0.5f }),
            now = now
        )

        // Arriving is a state change worth telling people about; arrival is reported once.
        if (assessment.state == ArrivalState.Arrived && !snapshot.arrival.hasArrived) {
            next = next.transitionTo(TripState.Completed, now) ?: next
        } else if (assessment.consecutiveInside > 0 && next.state == TripState.Active) {
            next = next.transitionTo(TripState.Arriving, now) ?: next
        } else if (next.state == TripState.Arriving && assessment.consecutiveInside == 0) {
            // Drove past and moved on: honest to go back to Active rather than claim arrival.
            next = next.transitionTo(TripState.Active, now) ?: next
        }

        // An ETA on every fix, from the device — no provider call.
        val eta = Eta.derive(next.route, progress, now) ?: snapshot.eta
        val wasState = trip.state
        snapshot = snapshot.copy(trip = next, progress = progress, eta = eta, arrival = assessment)

        if (next.state != wasState) {
            when (next.state) {
                TripState.Arriving -> effects.publish(TripEvent.Arriving, next, eta)
                TripState.Completed -> { effects.publish(TripEvent.Completed, next, eta); effects.setCollecting(false) }
                else -> Unit
            }
        } else if (eta != null && shouldPublishEta(eta, now)) {
            lastEtaPublishedAt = now
            effects.publish(TripEvent.EtaUpdated, next, eta)
        }

        offRouteSince = reroutePolicy.offRouteSince(offRouteSince, progress, now)
        if (next.state == TripState.Active) maybeReroute(next, progress, now)
        return snapshot
    }

    /** An ETA is worth sending at most once a minute; a viewer does not need it per fix. */
    private fun shouldPublishEta(eta: EtaSnapshot, now: Instant): Boolean {
        val last = lastEtaPublishedAt ?: return true
        return java.time.Duration.between(last, now) >= java.time.Duration.ofMinutes(1)
    }

    private suspend fun maybeReroute(trip: Trip, progress: TripProgress, now: Instant) {
        val decision = reroutePolicy.decide(trip, progress, offRouteSince, now)
        if (decision !is RerouteDecision.Reroute) return
        val outcome = gateway.plan(RouteRequest(progress.snapped, trip.destination, trip.route.mode, wantAlternatives = false))
        if (outcome !is RouteOutcome.Ok) {
            // A failed reroute keeps the old route: a person mid-journey must not lose their line.
            snapshot = snapshot.copy(error = (outcome as RouteOutcome.Err).error)
            return
        }
        val fresh = outcome.routes.primary
        shape = runCatching { fresh.shape() }.getOrDefault(shape)
        offRouteSince = null
        val rerouted = trip.following(fresh, now)
        snapshot = snapshot.copy(
            trip = rerouted,
            routes = outcome.routes,
            eta = Eta.fromPlan(fresh, now),
            progress = TripProgressCalculator.progress(progress.snapped, shape) ?: snapshot.progress,
            error = null
        )
        effects.publish(TripEvent.Rerouted, rerouted, snapshot.eta)
    }

    /** The person stops before arriving. Collection is released, and the people sharing are told. */
    suspend fun cancel(): TripSnapshot {
        val trip = snapshot.trip ?: return snapshot
        val cancelled = trip.transitionTo(TripState.Cancelled, clock.instant()) ?: return snapshot
        snapshot = snapshot.copy(trip = cancelled, progress = snapshot.progress, eta = null)
        effects.setCollecting(false)
        effects.publish(TripEvent.Cancelled, cancelled, null)
        return snapshot
    }

    /** Clears a finished trip from the surface. Nothing is kept: there is no trip history in this phase. */
    fun clear(): TripSnapshot {
        shape = emptyList()
        offRouteSince = null
        lastEtaPublishedAt = null
        snapshot = TripSnapshot(trip = null)
        return snapshot
    }
}
