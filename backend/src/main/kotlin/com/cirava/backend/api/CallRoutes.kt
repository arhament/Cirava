package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.calls.CallChange
import com.cirava.backend.calls.CallFailure
import com.cirava.backend.calls.CallOutcome
import com.cirava.contract.v1.AnswerCallRequest
import com.cirava.contract.v1.CallReasons
import com.cirava.contract.v1.CallResponse
import com.cirava.contract.v1.CallsResponse
import com.cirava.contract.v1.EndCallRequest
import com.cirava.contract.v1.IceServersResponse
import com.cirava.contract.v1.StartCallRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import java.time.Duration
import java.util.UUID

/**
 * Calls (docs/adr/0050). Four calls connect two phones — start with an offer, answer with an answer,
 * end, and a heartbeat while live — and the realtime frame or push that tells the other phone is only
 * ever "call X: ringing / answered / ended". No description or state rides a frame or a log line.
 */
fun Route.callRoutes(backend: Backend) {
    val calls = backend.calls
    val limiter = backend.rateLimiter
    val placePolicy = RateLimitPolicy("call-place", 30, Duration.ofMinutes(10))
    val callPolicy = RateLimitPolicy("call-write", 600, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("call-read", 600, Duration.ofMinutes(10), failClosed = false)
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    suspend fun ApplicationCall.publish(change: CallChange) {
        if (change.event != null) backend.realtime.publishCall(change.notify, change.call.id, change.event)
    }

    authenticated(backend.sessions) {
        route("/calls") {
            rateLimited(limiter, readPolicy, bySubject) {
                /** Where the phone may look for a path to the other phone. Empty means direct only. */
                get("/ice-servers") {
                    call.respond(IceServersResponse(calls.iceServers(call.actor.accountId), calls.relayAvailable, backend.clock.instant()))
                }
                get {
                    val actor = call.actor.accountId
                    call.respond(CallsResponse(calls.history(actor).map { it.toDto(actor) }, backend.clock.instant()))
                }
                get("/{callId}") {
                    val actor = call.actor.accountId
                    call.respond(CallResponse(calls.get(actor, callParam(call)).unwrap().toDto(actor), backend.clock.instant()))
                }
            }
            rateLimited(limiter, placePolicy, bySubject) {
                post {
                    val actor = call.actor.accountId
                    val change = calls.start(actor, decodeCall(StartCallRequest.serializer(), call.receiveText())).unwrap()
                    call.publish(change)
                    call.respond(HttpStatusCode.Created, CallResponse(change.call.toDto(actor), backend.clock.instant()))
                }
            }
            rateLimited(limiter, callPolicy, bySubject) {
                post("/{callId}/answer") {
                    val actor = call.actor.accountId
                    val request = decodeCall(AnswerCallRequest.serializer(), call.receiveText())
                    val change = calls.answer(actor, callParam(call), request.answerSdp).unwrap()
                    call.publish(change)
                    call.respond(CallResponse(change.call.toDto(actor), backend.clock.instant()))
                }
                post("/{callId}/end") {
                    val actor = call.actor.accountId
                    val text = call.receiveText()
                    val request = if (text.isBlank()) EndCallRequest() else decodeCall(EndCallRequest.serializer(), text)
                    val change = calls.end(actor, callParam(call), request.reason).unwrap()
                    call.publish(change)
                    call.respond(CallResponse(change.call.toDto(actor), backend.clock.instant()))
                }
                post("/{callId}/heartbeat") {
                    val actor = call.actor.accountId
                    call.respond(CallResponse(calls.heartbeat(actor, callParam(call)).unwrap().toDto(actor), backend.clock.instant()))
                }
            }
        }
    }
}

private fun callParam(call: ApplicationCall): UUID =
    call.parameters["callId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: throw ApiException(ErrorCode.NotFound, "There is no such call.", reason = CallReasons.CALL_NOT_FOUND)

private fun <T> CallOutcome<T>.unwrap(): T = when (this) {
    is CallOutcome.Ok -> value
    is CallOutcome.Err -> throw when (val f = failure) {
        is CallFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
        CallFailure.NotFound -> ApiException(ErrorCode.NotFound, "There is no such call.", reason = CallReasons.CALL_NOT_FOUND)
        is CallFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that with this call.", reason = f.reason)
        CallFailure.Busy -> ApiException(ErrorCode.Conflict, "One of you is already in a call.", reason = CallReasons.BUSY)
        is CallFailure.NotLive -> ApiException(ErrorCode.Conflict, "This call has already ${callEnding(f.current.state)}.", reason = CallReasons.NOT_LIVE)
    }
}

private fun callEnding(state: String) = when (state) {
    "Active" -> "been answered"
    "Missed" -> "stopped ringing"
    else -> "ended"
}

private fun <T> decodeCall(serializer: KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
}

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = false; encodeDefaults = true; explicitNulls = false }
