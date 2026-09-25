package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.authenticated
import com.cirava.backend.routing.InvalidRouteRequest
import com.cirava.backend.routing.RoutingError
import com.cirava.backend.routing.RoutingFailure
import com.cirava.contract.v1.PlanRouteRequest
import com.cirava.contract.v1.PlanRouteResponse
import com.cirava.contract.v1.RouteReasons
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.time.Duration

/**
 * Route planning over Cirava's API (docs/adr/0043).
 *
 * This endpoint exists because the routing key cannot live in the app: Google's Routes
 * API takes IP restrictions only, so an Android restriction would not protect it. Every
 * call here is authenticated, rate-limited per account, answered from a short cache when
 * the same question was already bought, and logged without a coordinate.
 */
fun Route.routeRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val routes = backend.routes
    // A route is an expensive request; this is the per-account ceiling on how many a
    // client can buy, well above honest use (a preview, a few alternatives, some reroutes)
    // and far below anything that could run up a bill.
    val planPolicy = RateLimitPolicy("routes-plan", 60, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        rateLimited(limiter, planPolicy, bySubject) {
            // One literal path: Ktor joins nested segments with '/', and the verb form
            // `routes:plan` is a single segment, not a `routes` resource with a child.
            post("/routes:plan") {
                val request = decode(PlanRouteRequest.serializer(), call.receiveText())
                val response: PlanRouteResponse = try {
                    routes.plan(request)
                } catch (e: InvalidRouteRequest) {
                    throw ApiException(ErrorCode.ValidationFailed, e.why)
                } catch (e: RoutingFailure) {
                    throw e.toApiException()
                }
                call.respond(response)
            }
        }
    }
}

/**
 * The provider's failure as something a person can be told. Each carries a reason so the
 * app can choose its own words; none carries provider text.
 */
private fun RoutingFailure.toApiException(): ApiException = when (error) {
    RoutingError.NoRouteFound -> ApiException(
        ErrorCode.NotFound,
        "There's no route there for that way of travelling.",
        reason = RouteReasons.NO_ROUTE_FOUND
    )
    RoutingError.DestinationUnreachable -> ApiException(
        ErrorCode.ValidationFailed,
        "That destination can't be routed to.",
        reason = RouteReasons.DESTINATION_UNREACHABLE
    )
    RoutingError.QuotaExceeded -> ApiException(
        ErrorCode.RateLimited,
        "Route planning is busy right now. Try again shortly.",
        reason = RouteReasons.QUOTA_EXCEEDED
    )
    RoutingError.NotConfigured -> ApiException(
        ErrorCode.Unavailable,
        "Route planning isn't available on this service.",
        reason = RouteReasons.ROUTING_NOT_CONFIGURED
    )
    RoutingError.Unavailable -> ApiException(
        ErrorCode.Unavailable,
        "Route planning couldn't be reached. Your last route is still shown.",
        reason = RouteReasons.ROUTING_UNAVAILABLE
    )
}

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}
