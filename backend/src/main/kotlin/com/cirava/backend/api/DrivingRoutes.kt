package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.driving.DrivingService
import com.cirava.contract.v1.DrivingLimits
import com.cirava.contract.v1.DrivingSummariesResponse
import com.cirava.contract.v1.PublishDrivingSummaryRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Duration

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
