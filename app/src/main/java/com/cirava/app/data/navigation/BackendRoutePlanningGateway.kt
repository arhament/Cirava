package com.cirava.app.data.navigation

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.EncodedPolyline
import com.cirava.app.domain.navigation.RouteError
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.RouteOutcome
import com.cirava.app.domain.navigation.RoutePlan
import com.cirava.app.domain.navigation.RoutePlanSet
import com.cirava.app.domain.navigation.RoutePlanningGateway
import com.cirava.app.domain.navigation.RouteRequest
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.contract.v1.PlanRouteRequest
import com.cirava.contract.v1.PlanRouteResponse
import com.cirava.contract.v1.RouteModes
import com.cirava.contract.v1.RoutePlanDto
import com.cirava.contract.v1.RoutePointDto
import com.cirava.contract.v1.RouteReasons
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

/**
 * Route planning through **Cirava's** backend (docs/adr/0043). The routing key lives on
 * the server because a Routes API key cannot be restricted to an Android app; this class
 * therefore holds no credential of its own beyond the person's session.
 *
 * It converts on the way in and out: a domain [RouteRequest] becomes the wire contract,
 * and the answer becomes [RoutePlan]s — the app never sees a provider's shape. Failures
 * become the domain's named [RouteError]s from the server's `reason`, so the surface can
 * word them itself.
 */
class BackendRoutePlanningGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : RoutePlanningGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun plan(request: RouteRequest): RouteOutcome {
        val body = PlanRouteRequest(
            origin = RoutePointDto(request.origin.latitude, request.origin.longitude),
            destination = RoutePointDto(request.destination.coordinate.latitude, request.destination.coordinate.longitude),
            destinationLabel = request.destination.label,
            mode = request.mode.wire(),
            alternatives = request.wantAlternatives,
            avoidTolls = request.avoidTolls,
            avoidHighways = request.avoidHighways
        )
        val outcome = session.withAccess { access -> call(access, body) }
        return when (outcome) {
            is AccountOutcome.Ok -> outcome.value
            AccountOutcome.Offline -> RouteOutcome.Err(RouteError.NoNetwork)
            AccountOutcome.SignedOut -> RouteOutcome.Err(RouteError.NotAuthorized)
            is AccountOutcome.Failed -> RouteOutcome.Err(RouteError.ProviderError)
        }
    }

    private suspend fun call(access: Secret, body: PlanRouteRequest): ApiResult<RouteOutcome> {
        val response: HttpResponse = try {
            client.post(baseUrl.trimEnd('/') + "/v1/routes:plan") {
                header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(PlanRouteRequest.serializer(), body))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ApiResult.Unreachable(e)
        }
        return try {
            if (response.status.isSuccess()) {
                val planned = json.decodeFromString(PlanRouteResponse.serializer(), response.bodyAsText())
                ApiResult.Ok(planned.toOutcome(body))
            } else {
                ApiResult.Ok(RouteOutcome.Err(response.toRouteError()))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A body Cirava cannot read is the service's failure, not a route.
            ApiResult.Ok(RouteOutcome.Err(RouteError.ProviderError))
        }
    }

    private fun PlanRouteResponse.toOutcome(request: PlanRouteRequest): RouteOutcome {
        val origin = Coordinate(request.origin.latitude, request.origin.longitude)
        val destination = com.cirava.app.domain.navigation.NavigationDestination.atPoint(
            Coordinate(request.destination.latitude, request.destination.longitude),
            request.destinationLabel
        )
        val mode = request.mode.toTravelMode()
        val plans = (listOf(primary) + alternatives).mapNotNull { it.toPlan(origin, destination, mode) }
        val head = plans.firstOrNull() ?: return RouteOutcome.Err(RouteError.ProviderError)
        return RouteOutcome.Ok(RoutePlanSet(head, plans.drop(1)))
    }

    /** A route Cirava cannot draw is not a route: an unusable polyline drops the option rather than crashing a screen. */
    private fun RoutePlanDto.toPlan(
        origin: Coordinate,
        destination: com.cirava.app.domain.navigation.NavigationDestination,
        mode: TravelMode
    ): RoutePlan? = runCatching {
        RoutePlan(
            id = RouteId(id),
            origin = origin,
            destination = destination,
            mode = mode,
            distanceMeters = distanceMeters,
            duration = Duration.ofSeconds(durationSeconds),
            polyline = EncodedPolyline(encodedPolyline),
            computedAt = computedAt,
            label = label
        )
    }.getOrNull()

    private suspend fun HttpResponse.toRouteError(): RouteError {
        val reason = runCatching {
            json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.jsonObject?.get("reason")?.jsonPrimitive?.content
        }.getOrNull()
        return when (reason) {
            RouteReasons.NO_ROUTE_FOUND -> RouteError.NoRouteFound
            RouteReasons.DESTINATION_UNREACHABLE -> RouteError.DestinationUnreachable
            RouteReasons.QUOTA_EXCEEDED -> RouteError.QuotaExceeded
            RouteReasons.ROUTING_NOT_CONFIGURED -> RouteError.NotConfigured
            RouteReasons.ROUTING_UNAVAILABLE -> RouteError.ProviderError
            else -> when (status.value) {
                401, 403 -> RouteError.NotAuthorized
                408 -> RouteError.Timeout
                429 -> RouteError.QuotaExceeded
                503 -> RouteError.NotConfigured
                else -> RouteError.ProviderError
            }
        }
    }

    companion object {
        fun TravelMode.wire(): String = when (this) {
            TravelMode.Drive -> RouteModes.DRIVE
            TravelMode.Walk -> RouteModes.WALK
            TravelMode.Cycle -> RouteModes.CYCLE
        }

        fun String.toTravelMode(): TravelMode = when (this) {
            RouteModes.WALK -> TravelMode.Walk
            RouteModes.CYCLE -> TravelMode.Cycle
            else -> TravelMode.Drive
        }
    }
}
