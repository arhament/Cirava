package com.cirava.backend.routing

import com.cirava.contract.v1.RouteModes
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.time.Duration

/** One route as the provider returned it, already reduced to what Cirava asked for. */
data class ProviderRoute(
    val distanceMeters: Int,
    val duration: Duration,
    val encodedPolyline: String,
    val label: String?
)

sealed interface RoutingOutcome {
    data class Ok(val routes: List<ProviderRoute>) : RoutingOutcome
    data class Err(val error: RoutingError) : RoutingOutcome
}

enum class RoutingError {
    NotConfigured,
    NoRouteFound,
    DestinationUnreachable,
    QuotaExceeded,
    Unavailable
}

/** The provider boundary. The routes service depends on this, never on an HTTP client. */
interface RoutesProvider {
    suspend fun compute(
        originLat: Double,
        originLon: Double,
        destinationLat: Double,
        destinationLon: Double,
        mode: String,
        alternatives: Boolean,
        avoidTolls: Boolean,
        avoidHighways: Boolean
    ): RoutingOutcome
}

/** No routing key in this deployment: every call says so, and nothing leaves the server. */
object UnconfiguredRoutesProvider : RoutesProvider {
    override suspend fun compute(
        originLat: Double, originLon: Double, destinationLat: Double, destinationLon: Double,
        mode: String, alternatives: Boolean, avoidTolls: Boolean, avoidHighways: Boolean
    ): RoutingOutcome = RoutingOutcome.Err(RoutingError.NotConfigured)
}

/**
 * Google's Routes API (`computeRoutes`), called **from the server** because an Android
 * application restriction does not apply to a web-service key — Google's own guidance is
 * to reach it through a proxy (docs/adr/0043).
 *
 * The field mask is the cost control: exactly `duration`, `distanceMeters`,
 * `polyline.encodedPolyline` and `routeLabels`, so the response cannot carry legs,
 * steps, manoeuvres or traffic payloads that Cirava neither renders nor stores. The log
 * records the status and how many routes came back — never a coordinate, never a
 * polyline, never the key.
 */
class GoogleRoutesProvider(
    private val apiKey: String,
    private val http: HttpClient,
    private val endpoint: String = "https://routes.googleapis.com/directions/v2:computeRoutes"
) : RoutesProvider {
    private val log = LoggerFactory.getLogger(GoogleRoutesProvider::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun compute(
        originLat: Double, originLon: Double, destinationLat: Double, destinationLon: Double,
        mode: String, alternatives: Boolean, avoidTolls: Boolean, avoidHighways: Boolean
    ): RoutingOutcome {
        val body = buildJsonObject {
            putJsonObject("origin") { putJsonObject("location") { putJsonObject("latLng") { put("latitude", originLat); put("longitude", originLon) } } }
            putJsonObject("destination") { putJsonObject("location") { putJsonObject("latLng") { put("latitude", destinationLat); put("longitude", destinationLon) } } }
            put("travelMode", travelMode(mode))
            if (mode == RouteModes.DRIVE) put("routingPreference", "TRAFFIC_AWARE")
            put("computeAlternativeRoutes", alternatives)
            if (avoidTolls || avoidHighways) {
                putJsonObject("routeModifiers") {
                    if (avoidTolls) put("avoidTolls", true)
                    if (avoidHighways) put("avoidHighways", true)
                }
            }
            putJsonArray("requestedReferenceRoutes") { }
        }
        val response = try {
            http.post(endpoint) {
                header("X-Goog-Api-Key", apiKey)
                header("X-Goog-FieldMask", FIELD_MASK)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("routes.compute transport={}", e::class.simpleName)
            return RoutingOutcome.Err(RoutingError.Unavailable)
        }

        val status = response.status.value
        if (status !in 200..299) {
            val error = classify(status)
            log.warn("routes.compute status={} error={}", status, error)
            return RoutingOutcome.Err(error)
        }
        val routes = runCatching { parse(response.bodyAsText()) }.getOrElse {
            log.warn("routes.compute unreadable={}", it::class.simpleName)
            return RoutingOutcome.Err(RoutingError.Unavailable)
        }
        log.info("routes.compute status={} routes={}", status, routes.size)
        // A 200 with no route is the provider saying there is none, not a failure to ask.
        return if (routes.isEmpty()) RoutingOutcome.Err(RoutingError.NoRouteFound) else RoutingOutcome.Ok(routes)
    }

    private fun parse(payload: String): List<ProviderRoute> =
        json.parseToJsonElement(payload).jsonObject["routes"]?.jsonArray.orEmpty().mapNotNull { element ->
            val route = element.jsonObject
            val polyline = route["polyline"]?.jsonObject?.get("encodedPolyline")?.jsonPrimitive?.content ?: return@mapNotNull null
            val distance = route["distanceMeters"]?.jsonPrimitive?.int ?: return@mapNotNull null
            val seconds = route["duration"]?.jsonPrimitive?.content?.removeSuffix("s")?.toDoubleOrNull()?.toLong() ?: return@mapNotNull null
            ProviderRoute(
                distanceMeters = distance,
                duration = Duration.ofSeconds(seconds),
                encodedPolyline = polyline,
                label = route["routeLabels"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content?.let(::readableLabel)
            )
        }

    companion object {
        /** Exactly what `RoutePlanDto` models. Requesting more would bill more and render nothing. */
        const val FIELD_MASK = "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.routeLabels"

        fun travelMode(mode: String): String = when (mode) {
            RouteModes.WALK -> "WALK"
            RouteModes.CYCLE -> "BICYCLE"
            else -> "DRIVE"
        }

        /** The provider's label turned into words a person would use. Unknown labels are dropped, not shown raw. */
        fun readableLabel(raw: String): String? = when (raw) {
            "DEFAULT_ROUTE" -> "Best route"
            "DEFAULT_ROUTE_ALTERNATE" -> "Alternative"
            "FUEL_EFFICIENT" -> "Fuel efficient"
            "SHORTER_DISTANCE" -> "Shorter"
            else -> null
        }

        fun classify(status: Int): RoutingError = when (status) {
            400 -> RoutingError.DestinationUnreachable
            403, 401 -> RoutingError.NotConfigured
            429 -> RoutingError.QuotaExceeded
            404 -> RoutingError.NoRouteFound
            else -> RoutingError.Unavailable
        }
    }
}
