package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Route planning over Cirava's own API (`POST /v1/routes:plan`).
 *
 * The client never talks to a routing provider: Google's Routes API takes IP
 * restrictions only — an Android application restriction does not apply to it — so a
 * routing key in the APK would be an unrestricted key in every user's pocket. The key
 * stays on the server, and this is the shape Cirava exposes instead (docs/adr/0043).
 */
@Serializable
data class RoutePointDto(val latitude: Double, val longitude: Double)

/** Travel modes Cirava offers. The wire keeps its own names so a provider's vocabulary cannot leak into the contract. */
object RouteModes {
    const val DRIVE = "Drive"
    const val WALK = "Walk"
    const val CYCLE = "Cycle"
    val all = setOf(DRIVE, WALK, CYCLE)
}

@Serializable
data class PlanRouteRequest(
    val origin: RoutePointDto,
    val destination: RoutePointDto,
    /** What to call the destination on screen. Never a provider id, and never stored by the server. */
    val destinationLabel: String,
    val mode: String = RouteModes.DRIVE,
    val alternatives: Boolean = false,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false
)

/** One computed route, reduced to the four things Cirava asked the provider for. */
@Serializable
data class RoutePlanDto(
    val id: String,
    val distanceMeters: Int,
    val durationSeconds: Long,
    val encodedPolyline: String,
    val label: String? = null,
    @Serializable(InstantIso::class) val computedAt: Instant
)

@Serializable
data class PlanRouteResponse(
    val primary: RoutePlanDto,
    val alternatives: List<RoutePlanDto> = emptyList(),
    /** True when the server answered from its short-lived cache instead of paying the provider again. */
    val cached: Boolean = false
)

/** Why a route could not be planned. Finer than the HTTP code, and free of provider text. */
object RouteReasons {
    const val NO_ROUTE_FOUND = "NoRouteFound"
    const val DESTINATION_UNREACHABLE = "DestinationUnreachable"
    const val ROUTING_UNAVAILABLE = "RoutingUnavailable"
    const val ROUTING_NOT_CONFIGURED = "RoutingNotConfigured"
    const val QUOTA_EXCEEDED = "QuotaExceeded"
}

/** Bounds the server enforces, published so the client refuses locally what the server would refuse anyway. */
object RouteLimits {
    const val MAX_LABEL_LENGTH = 80

    /** Beyond this, a route is not a journey this product plans. */
    const val MAX_DIRECT_DISTANCE_METERS = 2_000_000
}
