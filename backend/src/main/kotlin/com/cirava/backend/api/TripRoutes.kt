package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.trips.TripFailure
import com.cirava.backend.trips.TripOutcome
import com.cirava.backend.trips.toDto
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CircleTripsResponse
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TripReasons
import com.cirava.contract.v1.TripResponse
import com.cirava.contract.v1.UpdateTripRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Duration

/**
 * Trip routes (docs/adr/0043). A trip is written only by the person travelling and read
 * only through a circle that holds a share of *that* trip. Every route is authenticated,
 * every write is rate-limited per account, and nothing here carries a coordinate — not in
 * a request, not in a response, and not in a log line.
 */
fun Route.tripRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val trips = backend.trips
    val hub = backend.realtime
    // A progress report is cheap but frequent; the ceiling sits above an honest trip
    // (a start, a report every half minute for an hour, an arrival) and below a loop.
    val writePolicy = RateLimitPolicy("trip-write", 240, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("trip-read", 300, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/trips") {
            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    val request = decode(StartTripRequest.serializer(), call.receiveText())
                    val result = trips.start(actor.accountId, request).unwrap()
                    val dto = result.value.toDto()
                    if (result.viewers.isNotEmpty()) hub.publishTrip(result.viewers, dto)
                    call.respond(HttpStatusCode.Created, TripResponse(dto, backend.clock.instant()))
                }
                post("/{tripId}/progress") {
                    val actor = call.actor
                    val tripId = call.parameters["tripId"] ?: throw notFound()
                    val request = decode(UpdateTripRequest.serializer(), call.receiveText())
                    val result = trips.update(actor.accountId, tripId, request).unwrap()
                    val dto = result.value.toDto()
                    // A trip that has just ended is announced as ended, not as a last position: the
                    // viewer's copy goes away instead of freezing on screen.
                    if (result.viewers.isNotEmpty()) {
                        if (result.value.endedAt != null) hub.publishTripEnded(result.viewers, java.util.UUID.fromString(dto.tripId), "Ended")
                        else hub.publishTrip(result.viewers, dto)
                    }
                    call.respond(TripResponse(dto, backend.clock.instant()))
                }
                /** Withdraws one circle's view while the trip continues. The viewers are told at once. */
                delete("/{tripId}/shares/{circleId}") {
                    val actor = call.actor
                    val tripId = call.parameters["tripId"] ?: throw notFound()
                    val circleId = call.parameters["circleId"] ?: throw notFound()
                    val result = trips.revokeShare(actor.accountId, tripId, circleId).unwrap()
                    if (result.viewers.isNotEmpty()) {
                        hub.publishTripEnded(result.viewers, java.util.UUID.fromString(tripId), "Revoked")
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/circles/{circleId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get("/trips") {
                    val actor = call.actor
                    val circleId = uuid(call.parameters["circleId"])
                        ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
                    val rows = trips.circleTrips(actor.accountId, circleId)
                    call.respond(CircleTripsResponse(circleId.toString(), rows.map { it.toDto() }, backend.clock.instant()))
                }
            }
        }
    }
}

private fun uuid(s: String?): java.util.UUID? = s?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }

private fun notFound() = ApiException(ErrorCode.NotFound, "There is no such trip.", reason = TripReasons.TRIP_NOT_FOUND)

/** The service's refusal as something a person can be told, each with a reason the app can word itself. */
private fun <T> TripOutcome<T>.unwrap(): T = when (this) {
    is TripOutcome.Ok -> value
    is TripOutcome.Err -> throw when (val f = failure) {
        is TripFailure.NotFound -> notFound()
        is TripFailure.NotTheTraveller -> ApiException(
            ErrorCode.Forbidden, "Only the person travelling can change their trip.", reason = TripReasons.NOT_THE_TRAVELLER
        )
        is TripFailure.AlreadyEnded -> ApiException(
            ErrorCode.Conflict, "That trip has already finished.", reason = TripReasons.TRIP_ALREADY_ENDED
        )
        is TripFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
        is TripFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that in this circle.", reason = f.reason)
    }
}

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}
