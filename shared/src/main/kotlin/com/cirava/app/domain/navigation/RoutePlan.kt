package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.Coordinate
import java.time.Duration
import java.time.Instant

/** How the person is travelling. Only modes Cirava actually offers and a provider can route. */
enum class TravelMode {
    Drive,
    Walk,
    Cycle
}

@JvmInline
value class RouteId(val value: String) {
    init {
        require(value.isNotBlank() && value.length <= 64) { "a route id must be 1..64 characters" }
    }
}

/**
 * One computed way of getting there — the result of asking a provider once, reduced to
 * what Cirava needs (docs/adr/0043). Deliberately **not** a provider response: no legs,
 * no steps, no manoeuvres, no traffic payload, because nothing in this phase renders
 * them and storing them would mean storing a person's whole journey.
 *
 * [computedAt] is what makes a plan ageable: a duration computed twenty minutes ago is
 * not an ETA, and [EtaSnapshot] refuses to pretend otherwise.
 */
data class RoutePlan(
    val id: RouteId,
    val origin: Coordinate,
    val destination: NavigationDestination,
    val mode: TravelMode,
    val distanceMeters: Int,
    val duration: Duration,
    val polyline: EncodedPolyline,
    val computedAt: Instant,
    /** The provider's short name for this option ("fastest", "avoids tolls"), when it gave one. */
    val label: String? = null
) {
    init {
        require(distanceMeters >= 0) { "distance cannot be negative" }
        require(!duration.isNegative) { "duration cannot be negative" }
        require(label == null || label.length <= 60) { "a route label must be at most 60 characters" }
    }

    /** The shape, decoded. Callers that only draw or measure should decode once and keep the result. */
    fun shape(): List<Coordinate> = Polyline.decode(polyline)

    /** Arrival if travel starts now and the planned duration holds. Not an ETA — see [EtaSnapshot]. */
    fun arrivalIfStartingAt(departure: Instant): Instant = departure.plus(duration)

    override fun toString(): String =
        "RoutePlan(id=${id.value}, mode=$mode, distanceMeters=$distanceMeters, duration=$duration, computedAt=$computedAt)"
}

/**
 * What one planning request produced: the route Cirava offers first and any genuine
 * alternatives the provider returned. Alternatives are an option to show, never a
 * promise — a provider may return none, and the UI must read well when it does.
 */
data class RoutePlanSet(
    val primary: RoutePlan,
    val alternatives: List<RoutePlan> = emptyList()
) {
    init {
        require(alternatives.none { it.id == primary.id }) { "an alternative cannot be the primary route" }
        require(alternatives.distinctBy { it.id }.size == alternatives.size) { "alternatives must be distinct" }
        require(alternatives.all { it.mode == primary.mode }) { "every alternative travels the same way" }
    }

    val all: List<RoutePlan> get() = listOf(primary) + alternatives

    fun withPrimary(id: RouteId): RoutePlanSet {
        if (id == primary.id) return this
        val chosen = alternatives.firstOrNull { it.id == id } ?: return this
        return RoutePlanSet(chosen, all.filter { it.id != id })
    }
}

/** What a request for the person's origin and destination asks for. Preferences a provider can honour, nothing more. */
data class RouteRequest(
    val origin: Coordinate,
    val destination: NavigationDestination,
    val mode: TravelMode = TravelMode.Drive,
    /** Ask the provider for alternatives. Off by default: each one is data we may not show. */
    val wantAlternatives: Boolean = false,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false
) {
    /**
     * Identity of the *question*, not of the answer: two requests with this key would get
     * the same route, so the server can answer the second from cache instead of paying
     * for it again (docs/adr/0043 cost controls). Coordinates are rounded to ~11 m, which
     * is finer than any route differs and coarse enough for a moving origin to reuse.
     */
    fun cacheKey(): String = buildString {
        append(mode.name).append(':')
        append(round(origin.latitude)).append(',').append(round(origin.longitude)).append(':')
        append(round(destination.coordinate.latitude)).append(',').append(round(destination.coordinate.longitude)).append(':')
        append(if (wantAlternatives) 'a' else '-')
        append(if (avoidTolls) 't' else '-')
        append(if (avoidHighways) 'h' else '-')
    }

    private fun round(value: Double): String = String.format(java.util.Locale.US, "%.4f", value)

    override fun toString(): String = "RouteRequest(mode=$mode, alternatives=$wantAlternatives, avoidTolls=$avoidTolls, avoidHighways=$avoidHighways)"
}

/** Every way route planning can fail, each with its own honest explanation. No provider text passes through. */
enum class RouteError {
    /** No routing service is configured for this build. */
    NotConfigured,
    NoNetwork,
    Timeout,
    /** The provider's quota or Cirava's own cost limit was reached. */
    QuotaExceeded,
    /** The provider answered, and there is no route between these points for this mode. */
    NoRouteFound,
    /** The destination cannot be routed to at all (mid-ocean, unreachable island). */
    DestinationUnreachable,
    /** This device's session is not valid, so Cirava would not plan for it. */
    NotAuthorized,
    ProviderError
}

sealed interface RouteOutcome {
    data class Ok(val routes: RoutePlanSet) : RouteOutcome
    data class Err(val error: RouteError) : RouteOutcome
}

/**
 * The domain boundary for route planning. The trip domain and every screen depend on
 * this and never on a provider's HTTP or SDK types, so the implementation can be the
 * Routes API behind Cirava's backend today and something else later without the trip
 * domain changing (docs/adr/0043).
 */
interface RoutePlanningGateway {
    suspend fun plan(request: RouteRequest): RouteOutcome
}

/** The binding for a build with no routing service: it says so, and sends nothing. */
object UnavailableRoutePlanningGateway : RoutePlanningGateway {
    override suspend fun plan(request: RouteRequest): RouteOutcome = RouteOutcome.Err(RouteError.NotConfigured)
}
