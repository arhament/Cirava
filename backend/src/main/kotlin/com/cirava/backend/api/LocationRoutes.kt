package com.cirava.backend.api

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.location.cloud.LocationPublicationRules
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.location.LatestLocationRow
import com.cirava.backend.location.LocationAuditAction
import com.cirava.backend.location.LocationService
import com.cirava.backend.location.LocationStore
import com.cirava.backend.sessions.Authentication
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.LocationGrantDto
import com.cirava.contract.v1.LocationVisibilityResponse
import com.cirava.contract.v1.MemberLocationDto
import com.cirava.contract.v1.MemberLocationUnavailableDto
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.PublishLocationResponse
import com.cirava.contract.v1.RealtimeClientFrame
import com.cirava.contract.v1.RealtimeModes
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.RejectedPointDto
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.toKotlinDuration

/**
 * Location routes (docs/adr/0038, 0039). A point is published by its owner's device
 * and read only through a circle, where the server decides per member. Every route
 * is authenticated; every mutation is rate-limited per account; nothing about a
 * location reaches the log.
 */
private val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true; classDiscriminator = "type" }

object LocationReasons {
    const val PREFIX = "Location."
}

fun Route.locationRoutes(backend: Backend) {
    val locations = backend.locations
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val hub = backend.realtime
    val publishPolicy = RateLimitPolicy("location-publish", 120, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("location-read", 300, Duration.ofMinutes(10))
    val grantPolicy = RateLimitPolicy("location-grant", 60, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/location") {
            rateLimited(limiter, publishPolicy, bySubject) {
                post("/publish") {
                    val actor = call.actor
                    val request = decode(PublishLocationRequest.serializer(), call.receiveText())
                    if (request.points.isEmpty() || request.points.size > LocationPublicationRules.MAX_POINTS_PER_PUBLISH) throw ApiException(ErrorCode.ValidationFailed, "A publish carries between 1 and ${LocationPublicationRules.MAX_POINTS_PER_PUBLISH} points.")
                    val result = locations.publish(actor.accountId, actor.deviceId, request.points)
                    // Realtime fan-out to whoever the service found entitled, per circle they hold the grant in.
                    if (result.visibleTo.isNotEmpty()) {
                        backend.db.read { tx -> LocationStore.latest(tx, actor.accountId) }?.let { row -> hub.publishLocation(result.visibleTo, row.toDto(backend.clock.instant())) }
                    }
                    call.respond(PublishLocationResponse(result.accepted, result.rejected.map { RejectedPointDto(it.first, it.second) }, result.latestCapturedAt, backend.clock.instant()))
                }
                delete("/publish") {
                    val actor = call.actor
                    val viewers = locations.stopPublishing(actor.accountId, actor.deviceId)
                    viewers.forEach { (circleId, recipients) -> recipients.forEach { hub.publishVisibility(circleId, actor.accountId, it, "Ended") } }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
            rateLimited(limiter, readPolicy, bySubject) {
                get("/visibility") {
                    val actor = call.actor
                    val v = locations.visibility(actor.accountId)
                    call.respond(LocationVisibilityResponse(v.given.map { it.toDto() }, v.received.map { it.toDto() }, v.latest?.toDto(v.serverTime), v.serverTime))
                }
            }
            rateLimited(limiter, grantPolicy, bySubject) {
                delete("/history") {
                    val actor = call.actor
                    locations.deleteMyLocationData(actor.accountId)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        route("/circles/{circleId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get("/locations") {
                    val actor = call.actor
                    val circleId = uuid(call.parameters["circleId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
                    val snapshot = locations.circleSnapshot(actor.accountId, circleId).unwrap()
                    call.response.header("ETag", "\"" + snapshot.version + "\"")
                    if (call.request.header("If-None-Match")?.trim('"') == snapshot.version) { call.respond(HttpStatusCode.NotModified); return@get }
                    call.respond(CircleLocationsResponse(
                        circleId.toString(),
                        snapshot.visible.map { it.row.toDto(snapshot.serverTime, it.freshness) },
                        snapshot.unavailable.map { MemberLocationUnavailableDto(it.accountId.toString(), it.reason) },
                        snapshot.version, snapshot.serverTime
                    ))
                }
            }
            rateLimited(limiter, readPolicy, bySubject) {
                // Somebody's recent trail, for a person they share with (2026-11-29).
                get("/members/{memberId}/history") {
                    val actor = call.actor
                    val circleId = uuid(call.parameters["circleId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
                    val member = uuid(call.parameters["memberId"]) ?: throw ApiException(ErrorCode.NotFound, "There is nobody here by that id.")
                    val h = locations.memberHistory(actor.accountId, circleId, member).unwrap()
                    call.respond(com.cirava.contract.v1.MemberHistoryResponse(
                        member.toString(), h.since,
                        h.points.map { com.cirava.contract.v1.HistoryPointDto(it.coordinate.latitude, it.coordinate.longitude, it.capturedAt, it.accuracyMeters, it.precision.name) },
                        h.serverTime
                    ))
                }
            }
            rateLimited(limiter, grantPolicy, bySubject) {
                post("/location-grants") {
                    val actor = call.actor
                    val circleId = uuid(call.parameters["circleId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
                    val body = call.receiveText()
                    val request = decode(CreateLocationGrantRequest.serializer(), body)
                    val recipient = uuid(request.recipientAccountId) ?: throw ApiException(ErrorCode.ValidationFailed, "recipientAccountId must be an id.")
                    call.idempotently(backend.idempotency, actor.accountId.toString(), body, requireKey = false) {
                        val grant = locations.grant(actor.accountId, circleId, recipient, request.validForSeconds?.let { Duration.ofSeconds(it) }).unwrap()
                        hub.publishVisibility(circleId, actor.accountId, recipient, "Granted")
                        IdempotentResult(HttpStatusCode.Created, json.encodeToString(LocationGrantDto.serializer(), grant.toDto()))
                    }
                }
            }
        }

        rateLimited(limiter, grantPolicy, bySubject) {
            delete("/location-grants/{grantId}") {
                val actor = call.actor
                val grantId = uuid(call.parameters["grantId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such grant.")
                val grant = locations.revoke(actor.accountId, grantId).unwrap()
                val circleId = UUID.fromString(grant.circleId.value)
                val recipient = UUID.fromString(grant.recipient.value)
                hub.publishVisibility(circleId, actor.accountId, recipient, "Ended")
                call.respond(grant.toDto())
            }
        }
    }

    // ---- realtime ---------------------------------------------------------------------------------------------------------
    // Authenticated by the first frame (the token never travels in the URL, which proxies log). Subscriptions are
    // accepted only for circles the caller may view, and every delivered point was decided by the evaluator.
    if (backend.config.location.realtime == RealtimeModes.WEBSOCKET) {
        webSocket("/realtime") {
            val first = withTimeoutOrNull(5_000) { incoming.receive() } as? Frame.Text
            val auth = first?.let { runCatching { json.decodeFromString(RealtimeClientFrame.serializer(), it.readText()) }.getOrNull() } as? RealtimeClientFrame.Auth
            val actor = auth?.let { (sessions.authenticate(it.accessToken) as? Authentication.Valid)?.actor }
            if (actor == null) {
                send(Frame.Text(json.encodeToString(RealtimeServerFrame.serializer(), RealtimeServerFrame.Closing("Unauthorized"))))
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized")); return@webSocket
            }
            val connection = hub.open(actor, backend.clock.instant())
            val writer = launch { connection.outbound.consumeEach { send(Frame.Text(json.encodeToString(RealtimeServerFrame.serializer(), it))) } }
            try {
                send(Frame.Text(json.encodeToString(RealtimeServerFrame.serializer(), RealtimeServerFrame.Ready(connection.id, backend.clock.instant()))))
                for (frame in incoming) {
                    val text = (frame as? Frame.Text)?.readText() ?: continue
                    val message = runCatching { json.decodeFromString(RealtimeClientFrame.serializer(), text) }.getOrNull() ?: continue
                    when (message) {
                        is RealtimeClientFrame.Subscribe -> {
                            val circleId = uuid(message.circleId)
                            val snapshot = circleId?.let { locations.circleSnapshot(actor.accountId, it) }
                            if (circleId == null || snapshot !is CircleOutcome.Ok || !hub.subscribe(connection, circleId)) {
                                backend.db.transaction { tx -> LocationStore.audit(tx, actor.accountId, actor.accountId, circleId, LocationAuditAction.SubscriptionDenied, backend.clock.instant(), actor.deviceId) }
                                connection.outbound.trySend(RealtimeServerFrame.Denied(message.circleId, "NotAllowed"))
                            } else connection.outbound.trySend(RealtimeServerFrame.Subscribed(message.circleId, snapshot.value.version))
                        }
                        is RealtimeClientFrame.Unsubscribe -> uuid(message.circleId)?.let { hub.unsubscribe(connection, it) }
                        RealtimeClientFrame.Ping -> connection.outbound.trySend(RealtimeServerFrame.Pong)
                        is RealtimeClientFrame.Auth -> Unit
                    }
                    // A session signed out, expired or locked mid-connection is caught at the next frame; the hub is also told
                    // directly on revocation. The session is checked, not the access token the socket opened with: that token
                    // expires after 15 minutes and is replaced on every refresh, neither of which ends the session.
                    if (!sessions.isLive(actor.sessionId)) { hub.close(connection, RealtimeServerFrame.Closing("SessionEnded")); break }
                }
            } finally {
                // Closing the outbound channel lets the writer drain what is queued — the Closing frame above all —
                // before the socket goes; a cancelled writer would drop the reason the client is owed.
                hub.close(connection)
                withTimeoutOrNull(2_000) { writer.join() }
                writer.cancel()
            }
        }
    }
}

internal fun LatestLocationRow.toDto(now: Instant, freshness: String? = null): MemberLocationDto = MemberLocationDto(
    accountId = accountId.toString(), latitude = coordinate.latitude, longitude = coordinate.longitude, capturedAt = capturedAt, serverReceivedAt = receivedAt,
    accuracyMeters = accuracyMeters, precision = precision.name, source = source.name, mocked = mocked, speedMps = speedMps, bearingDegrees = bearingDegrees, deviceSeq = deviceSeq,
    freshness = freshness ?: com.cirava.app.domain.location.FreshnessPolicy.InitialDefaults.classify(java.time.Duration.between(capturedAt, now).toKotlinDuration().coerceAtLeast(kotlin.time.Duration.ZERO)).toString(),
    // Carried under the same grant as the position and no other: an activity is strictly less than a
    // coordinate, so it needs no new consent and gets none. A member this caller may not see never
    // reaches this function — they are in the unavailable list, where "not shared" is a fact about
    // consent rather than an activity (docs/adr/0046).
    activity = activity, activityCertainty = activityCertainty, activityAt = activityAt,
    // The battery, under the same grant as the position (2026-11-29).
    batteryPercent = batteryPercent, charging = batteryCharging, batteryAt = batteryAt
)

internal fun LocationShareGrant.toDto() = LocationGrantDto(id.value, circleId.value, granter.value, recipient.value, scope.name, createdAt, expiresAt, state.name, revokedAt)

private fun uuid(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}

private fun <T> CircleOutcome<T>.unwrap(): T = when (this) {
    is CircleOutcome.Ok -> value
    is CircleOutcome.Err -> throw when (val e = error) {
        is CircleError.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that in this circle.", reason = CircleReasons.DENIED_PREFIX + e.reason.name)
        CircleError.CircleNotFound -> ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
        CircleError.GrantNotFound -> ApiException(ErrorCode.NotFound, "There is no such grant.", reason = LocationReasons.PREFIX + "GrantNotFound")
        // A trail that is not yours to read looks the same as one that does not exist (2026-11-29).
        CircleError.MembershipNotFound -> ApiException(ErrorCode.NotFound, "There is nobody here by that id.", reason = CircleReasons.MEMBERSHIP_NOT_FOUND)
        is CircleError.InvalidInput -> ApiException(ErrorCode.ValidationFailed, e.message, reason = CircleReasons.INVALID_INPUT)
        else -> ApiException(ErrorCode.Conflict, "That isn't possible right now.", reason = CircleReasons.INVALID_INPUT)
    }
}
