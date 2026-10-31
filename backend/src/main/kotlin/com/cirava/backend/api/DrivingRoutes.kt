package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.driving.DrivingPresenceService
import com.cirava.backend.driving.DrivingService
import com.cirava.contract.v1.CircleDrivingResponse
import com.cirava.contract.v1.DrivingLimits
import com.cirava.contract.v1.DrivingPresenceRequest
import com.cirava.contract.v1.DrivingSummariesResponse
import com.cirava.contract.v1.PublishDrivingSummaryRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Duration
import java.util.UUID

/**
 * Driving summaries (docs/adr/0046).
 *
 * **Every route here is the actor's own.** There is no `{accountId}` and no circle in any path, and
 * that is a consequence rather than an omission: the `DrivingShareGrant` that `Action.ViewDriving`
 * consults has no server table — it is device-local from Phase 9 — so a cross-member read could not be
 * authorized by the person's consent, only by something standing in for it. Sharing driving history
 * needs a consent model nobody has designed, and it is deferred with that reason recorded.
 *
 * So there is no `PermissionEvaluator` call below, because there is no question: the subject of every
 * read is the bearer of the token. `/v1/account` works the same way.
 */
fun Route.drivingRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val driving = backend.driving

    // A phone uploads a handful of summaries when a drive ends or a queue drains, and reads its own
    // history when a screen opens. Neither is chatty.
    val writePolicy = RateLimitPolicy("driving-write", 120, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("driving-read", 300, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/driving") {
            rateLimited(limiter, writePolicy, bySubject) {
                /**
                 * Drives this phone has finished. Idempotent on the device's own id, so draining a
                 * queue twice after a tunnel cannot double-count a journey.
                 */
                post("/summaries") {
                    val actor = call.actor
                    val request = decodeDriving(PublishDrivingSummaryRequest.serializer(), call.receiveText())
                    when (val outcome = driving.publish(actor.accountId, request.summaries)) {
                        is DrivingService.Outcome.Ok -> call.respond(
                            // 201 only when something was actually created; a retry is 200, the same
                            // distinction messaging makes for a resent message.
                            if (outcome.value.stored > 0) HttpStatusCode.Created else HttpStatusCode.OK,
                            DrivingSummariesResponse(emptyList(), backend.clock.instant())
                        )
                        is DrivingService.Outcome.Refused -> throw ApiException(
                            ErrorCode.ValidationFailed, "Those drives couldn't be saved.",
                            reason = (outcome.failure as DrivingService.Failure.Invalid).reason
                        )
                    }
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                /**
                 * Whether this person is in driving mode, and the one circle they let see it. The whole
                 * state each time, so a retry is harmless; null circle keeps it private.
                 */
                put("/presence") {
                    val actor = call.actor
                    val request = decodeDriving(DrivingPresenceRequest.serializer(), call.receiveText())
                    val circleId = request.circleId?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw ApiException(
                        ErrorCode.ValidationFailed, "The request body is not valid.", reason = com.cirava.contract.v1.DrivingReasons.MALFORMED) }
                    when (val outcome = backend.drivingPresence.put(actor.accountId, circleId, request.active, request.since)) {
                        is DrivingPresenceService.Outcome.Ok -> call.respond(HttpStatusCode.NoContent)
                        is DrivingPresenceService.Outcome.Refused -> throw ApiException(
                            if (outcome.reason == com.cirava.contract.v1.DrivingReasons.NOT_A_MEMBER) ErrorCode.Forbidden else ErrorCode.ValidationFailed,
                            if (outcome.reason == com.cirava.contract.v1.DrivingReasons.NOT_A_MEMBER) "You can only share driving mode with a circle you're in."
                            else "The request body is not valid.",
                            reason = outcome.reason
                        )
                    }
                }
            }

            rateLimited(limiter, readPolicy, bySubject) {
                /** This person's own drives, newest first. A limit past the maximum is clamped. */
                get("/summaries") {
                    val actor = call.actor
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                    call.respond(DrivingSummariesResponse(driving.history(actor.accountId, limit), backend.clock.instant()))
                }

                /**
                 * Descriptive totals: counts and sums of things that happened. No score, no rating, no
                 * risk number, and nothing inferred about health, mood or dangerousness.
                 */
                get("/insights") {
                    val actor = call.actor
                    val days = call.request.queryParameters["days"]?.toLongOrNull() ?: 7L
                    call.respond(driving.insights(actor.accountId, days))
                }
            }
        }

        rateLimited(limiter, readPolicy, bySubject) {
            /**
             * Who in this circle lets it see their driving mode, and whether they are driving now.
             * Only for the circle's active members; anybody else is told it does not exist.
             */
            get("/circles/{circleId}/driving") {
                val actor = call.actor
                val circleId = runCatching { UUID.fromString(call.parameters["circleId"]) }.getOrNull()
                    ?: throw ApiException(ErrorCode.NotFound, "There is nothing at this address.")
                val members = backend.drivingPresence.forCircle(actor.accountId, circleId)
                    ?: throw ApiException(ErrorCode.NotFound, "There is nothing at this address.")
                call.respond(CircleDrivingResponse(members, backend.clock.instant()))
            }
        }
    }
}

private val drivingJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

private fun <T> decodeDriving(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    drivingJson.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", reason = com.cirava.contract.v1.DrivingReasons.MALFORMED)
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", reason = com.cirava.contract.v1.DrivingReasons.MALFORMED)
}
