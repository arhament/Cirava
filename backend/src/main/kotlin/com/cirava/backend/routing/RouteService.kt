package com.cirava.backend.routing

import com.cirava.backend.persistence.RedisStore
import com.cirava.contract.v1.PlanRouteRequest
import com.cirava.contract.v1.PlanRouteResponse
import com.cirava.contract.v1.RouteLimits
import com.cirava.contract.v1.RouteModes
import com.cirava.contract.v1.RoutePlanDto
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What the caller asked for was not a route Cirava will plan. */
class InvalidRouteRequest(val why: String) : Exception(why)

/**
 * Route planning as Cirava offers it: validate, answer from cache when the same question
 * was already paid for, otherwise ask the provider once and remember the answer briefly.
 *
 * The cache is the cost control that a client cannot be trusted with (docs/adr/0043): the
 * key is the *question* — mode, preferences and both endpoints rounded to ~11 m — so a
 * person re-opening the preview, or two people in the same car, do not each buy a route.
 * Its TTL is short because a route's duration ages; stale routes would be worse than a
 * second request.
 *
 * Nothing about a route is persisted. The cache holds a computed answer for minutes, in
 * Redis, keyed by a hash — no account, no label, no plaintext coordinate.
 */
class RouteService(
    private val provider: RoutesProvider,
    private val redis: RedisStore,
    private val clock: Clock,
    private val cacheTtl: Duration = Duration.ofMinutes(3)
) {
    private val log = LoggerFactory.getLogger(RouteService::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun plan(request: PlanRouteRequest): PlanRouteResponse {
        validate(request)
        val key = cacheKey(request)

        redis.get(key)?.let { cached ->
            runCatching { json.decodeFromString(PlanRouteResponse.serializer(), cached) }
                .onSuccess { log.info("routes.plan cache=hit routes={}", 1 + it.alternatives.size); return it.copy(cached = true) }
        }

        val outcome = provider.compute(
            originLat = request.origin.latitude,
            originLon = request.origin.longitude,
            destinationLat = request.destination.latitude,
            destinationLon = request.destination.longitude,
            mode = request.mode,
            alternatives = request.alternatives,
            avoidTolls = request.avoidTolls,
            avoidHighways = request.avoidHighways
        )
        val routes = when (outcome) {
            is RoutingOutcome.Ok -> outcome.routes
            is RoutingOutcome.Err -> throw RoutingFailure(outcome.error)
        }
        val now = clock.instant()
        val plans = routes.map { route ->
            RoutePlanDto(
                id = UUID.randomUUID().toString(),
                distanceMeters = route.distanceMeters,
                durationSeconds = route.duration.seconds,
                encodedPolyline = route.encodedPolyline,
                label = route.label,
                computedAt = now
            )
        }
        val response = PlanRouteResponse(primary = plans.first(), alternatives = plans.drop(1), cached = false)
        runCatching { redis.setWithTtl(key, json.encodeToString(PlanRouteResponse.serializer(), response), cacheTtl) }
        log.info("routes.plan cache=miss routes={}", plans.size)
        return response
    }

    private fun validate(request: PlanRouteRequest) {
        if (request.mode !in RouteModes.all) throw InvalidRouteRequest("That travel mode is not one Cirava plans for.")
        if (request.destinationLabel.isBlank() || request.destinationLabel.length > RouteLimits.MAX_LABEL_LENGTH) {
            throw InvalidRouteRequest("Give the destination a name of up to ${RouteLimits.MAX_LABEL_LENGTH} characters.")
        }
        listOf(request.origin.latitude, request.destination.latitude).forEach {
            if (it < -90.0 || it > 90.0 || it.isNaN()) throw InvalidRouteRequest("That is not a latitude.")
        }
        listOf(request.origin.longitude, request.destination.longitude).forEach {
            if (it < -180.0 || it > 180.0 || it.isNaN()) throw InvalidRouteRequest("That is not a longitude.")
        }
        val straight = haversine(
            request.origin.latitude, request.origin.longitude,
            request.destination.latitude, request.destination.longitude
        )
        // A request across the planet is a bug or an abuse, and it costs the same as a real one.
        if (straight > RouteLimits.MAX_DIRECT_DISTANCE_METERS) throw InvalidRouteRequest("That destination is too far away to plan a route to.")
        if (straight < 10.0) throw InvalidRouteRequest("You are already there.")
    }

    /** The question's identity: mode, preferences and both endpoints at ~11 m, hashed so Redis holds no coordinate. */
    fun cacheKey(request: PlanRouteRequest): String {
        val question = buildString {
            append(request.mode).append('|')
            append(round(request.origin.latitude)).append(',').append(round(request.origin.longitude)).append('|')
            append(round(request.destination.latitude)).append(',').append(round(request.destination.longitude)).append('|')
            append(if (request.alternatives) 'a' else '-')
            append(if (request.avoidTolls) 't' else '-')
            append(if (request.avoidHighways) 'h' else '-')
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(question.toByteArray())
        return "route:" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun round(value: Double): String = String.format(Locale.US, "%.4f", value)

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * asin(sqrt(abs(a).coerceIn(0.0, 1.0)))
    }
}

/** The provider refused or could not answer; the route resource turns this into an API error. */
class RoutingFailure(val error: RoutingError) : Exception(error.name)
