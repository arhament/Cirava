package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import java.time.Duration
import java.time.Instant

@JvmInline
value class TripId(val value: String) {
    init {
        require(value.isNotBlank() && value.length <= 64) { "a trip id must be 1..64 characters" }
    }
}

/**
 * Where a trip is in its life. A trip is not a route and not a navigation screen: it is
 * the person's journey, and it outlives any particular route computed for it
 * (docs/adr/0043).
 *
 * `Arriving` is a real state rather than a flag, because it is when Cirava changes
 * behaviour — it tells the people the person shared with, and it stops asking for
 * reroutes.
 */
enum class TripState {
    /** Planned with a route, not yet under way. Nothing is shared and no location is being collected for it. */
    Planned,

    /** The person started it; waiting for the first fix good enough to place them on the route. */
    Started,

    /** Under way, with progress and an ETA. */
    Active,

    /** Close enough to the destination that arrival is being confirmed ([ArrivalPolicy]). */
    Arriving,

    /** Arrived. Terminal. */
    Completed,

    /** The person stopped it before arriving. Terminal. */
    Cancelled,

    /** Abandoned: no usable location for long enough that Cirava will not claim to be tracking it. Terminal. */
    Abandoned,

    /** Cirava could not keep it: no route, no authorisation, no service. Terminal. */
    Failed;

    val isTerminal: Boolean get() = this == Completed || this == Cancelled || this == Abandoned || this == Failed

    /** Live states consume location and may publish to the people the person shared with. */
    val isLive: Boolean get() = this == Started || this == Active || this == Arriving
}

/**
 * The trip state machine. Every edge not listed is invalid, and the exhaustive table in
 * `TripTransitionsTest` is the contract.
 *
 * Deliberate edges: `Arriving` can fall back to `Active` (the person drove past and is
 * moving away again — arrival was not confirmed), and any live state can be `Abandoned`,
 * because losing location is not the same as arriving and must never be reported as it.
 */
object TripTransitions {

    private val allowed: Map<TripState, Set<TripState>> = mapOf(
        TripState.Planned to setOf(TripState.Started, TripState.Cancelled, TripState.Failed),
        TripState.Started to setOf(TripState.Active, TripState.Arriving, TripState.Cancelled, TripState.Abandoned, TripState.Failed),
        TripState.Active to setOf(TripState.Arriving, TripState.Completed, TripState.Cancelled, TripState.Abandoned, TripState.Failed),
        TripState.Arriving to setOf(TripState.Completed, TripState.Active, TripState.Cancelled, TripState.Abandoned, TripState.Failed),
        TripState.Completed to emptySet(),
        TripState.Cancelled to emptySet(),
        TripState.Abandoned to emptySet(),
        TripState.Failed to emptySet()
    )

    fun canTransition(from: TripState, to: TripState): Boolean = to in allowed.getValue(from)
}

/**
 * One journey. Holds the destination, the route currently being followed, and the
 * lifecycle — and nothing about *how* it is drawn or navigated.
 *
 * The route is replaceable: a reroute swaps [route] and bumps [rerouteCount] while the
 * trip, its id and its shares stay the same. That is the whole reason a trip and a route
 * are separate types.
 *
 * [toString] names no coordinate and no polyline: a trip is a statement about where
 * someone is going, which never belongs in a log (docs/adr/0043).
 */
data class Trip(
    val id: TripId,
    val subject: AccountId,
    val destination: NavigationDestination,
    val route: RoutePlan,
    val state: TripState = TripState.Planned,
    val plannedAt: Instant,
    val startedAt: Instant? = null,
    val endedAt: Instant? = null,
    val rerouteCount: Int = 0,
    /** When a route was last computed for this trip — the clock the reroute cooldown reads. */
    val routeComputedAt: Instant = route.computedAt
) {
    init {
        require(rerouteCount >= 0) { "reroute count cannot be negative" }
        require(startedAt == null || !startedAt.isBefore(plannedAt)) { "a trip cannot start before it was planned" }
        require(endedAt == null || !endedAt.isBefore(startedAt ?: plannedAt)) { "a trip cannot end before it began" }
        require(!state.isLive || (startedAt != null && endedAt == null)) { "a live trip has started and has not ended" }
        require(!state.isTerminal || endedAt != null) { "a finished trip records when it finished" }
        require(state != TripState.Planned || (startedAt == null && endedAt == null)) { "a planned trip has neither start nor end" }
        require(route.destination.coordinate == destination.coordinate) { "the route must lead to this trip's destination" }
    }

    fun elapsedAt(now: Instant): Duration {
        val from = startedAt ?: return Duration.ZERO
        return Duration.between(from, endedAt ?: now).let { if (it.isNegative) Duration.ZERO else it }
    }

    /** Moves to [next] if the machine allows it; returns null when the caller asked for an invalid edge. */
    fun transitionTo(next: TripState, now: Instant): Trip? {
        if (!TripTransitions.canTransition(state, next)) return null
        return copy(
            state = next,
            startedAt = if (next == TripState.Started && startedAt == null) now else startedAt,
            endedAt = if (next.isTerminal && next != TripState.Planned) now else endedAt
        )
    }

    /** Follows a freshly computed route. The trip, its id and its shares are untouched. */
    fun following(newRoute: RoutePlan, now: Instant): Trip =
        copy(route = newRoute, rerouteCount = rerouteCount + 1, routeComputedAt = now)

    override fun toString(): String =
        "Trip(id=${id.value}, state=$state, destination=${destination.label}, reroutes=$rerouteCount)"
}
