package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.automation.AutomationService
import com.cirava.contract.v1.AutomationExecutionsResponse
import com.cirava.contract.v1.AutomationReasons
import com.cirava.contract.v1.AutomationResponseBody
import com.cirava.contract.v1.AutomationsResponse
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.SetAutomationEnabledRequest
import com.cirava.contract.v1.UpdateAutomationRequest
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
import java.util.UUID

/**
 * Automation rules (docs/adr/0046).
 *
 * A refusal that means "not yours at all" is reported as **absent**, the same decision ADR 0045 made
 * for conversations: a 403 on a rule id confirms the rule exists and whose it is, to somebody who
 * guessed an id.
 */
fun Route.automationRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val automations = backend.automations

    // Writes are a person tapping Save; reads are a screen opening. Neither is chatty, and neither is
    // the path an automation itself takes — a rule firing writes through the services it calls.
    val writePolicy = RateLimitPolicy("automation-write", 120, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("automation-read", 300, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/automations") {
            rateLimited(limiter, readPolicy, bySubject) {
                /** The caller's own rules. A circle's are read through the circle, below. */
                get {
                    val actor = call.actor
                    call.respond(AutomationsResponse(automations.mine(actor.accountId), backend.clock.instant()))
                }

                get("/{automationId}/executions") {
                    val actor = call.actor
                    val id = call.parameters["automationId"] ?: ""
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                    when (val outcome = automations.executions(actor.accountId, id, limit)) {
                        is AutomationService.Outcome.Ok ->
                            call.respond(AutomationExecutionsResponse(outcome.value, backend.clock.instant()))
                        is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                    }
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    val request = decodeAutomation(CreateAutomationRequest.serializer(), call.receiveText())
                    when (
                        val outcome = automations.create(
                            actor.accountId, request.automationId, request.circleId, request.subjectId,
                            request.trigger, request.conditions, request.action, request.cooldownSeconds
                        )
                    ) {
                        is AutomationService.Outcome.Ok -> call.respond(
                            // A retried create is the rule that already exists, answered 200. Only a
                            // rule actually made is a 201 — the distinction messaging makes for a
                            // resent message, and for the same reason.
                            if (outcome.value.duplicate) HttpStatusCode.OK else HttpStatusCode.Created,
                            AutomationResponseBody(outcome.value.automation, outcome.value.duplicate, backend.clock.instant())
                        )
                        is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                    }
                }

                post("/{automationId}") {
                    val actor = call.actor
                    val request = decodeAutomation(UpdateAutomationRequest.serializer(), call.receiveText())
                    val id = call.parameters["automationId"] ?: ""
                    when (
                        val outcome = automations.update(
                            actor.accountId, id, request.ifVersion, request.trigger,
                            request.conditions, request.action, request.cooldownSeconds
                        )
                    ) {
                        is AutomationService.Outcome.Ok ->
                            call.respond(AutomationResponseBody(outcome.value, false, backend.clock.instant()))
                        is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                    }
                }

                post("/{automationId}/enabled") {
                    val actor = call.actor
                    val request = decodeAutomation(SetAutomationEnabledRequest.serializer(), call.receiveText())
                    val id = call.parameters["automationId"] ?: ""
                    when (val outcome = automations.setEnabled(actor.accountId, id, request.enabled)) {
                        is AutomationService.Outcome.Ok ->
                            call.respond(AutomationResponseBody(outcome.value, false, backend.clock.instant()))
                        is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                    }
                }

                delete("/{automationId}") {
                    val actor = call.actor
                    when (val outcome = automations.delete(actor.accountId, call.parameters["automationId"] ?: "")) {
                        is AutomationService.Outcome.Ok -> call.respond(HttpStatusCode.NoContent)
                        is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                    }
                }
            }
        }

        /** A circle's rules: part of how that circle behaves, so any active member may read them. */
        rateLimited(limiter, readPolicy, bySubject) {
            get("/circles/{circleId}/automations") {
                val actor = call.actor
                val circleId = runCatching { UUID.fromString(call.parameters["circleId"]) }.getOrNull()
                    ?: throw ApiException(ErrorCode.NotFound, "That circle isn't here.", reason = AutomationReasons.NOT_FOUND)
                when (val outcome = automations.inCircle(actor.accountId, circleId)) {
                    is AutomationService.Outcome.Ok ->
                        call.respond(AutomationsResponse(outcome.value, backend.clock.instant()))
                    is AutomationService.Outcome.Refused -> throw outcome.failure.toApi()
                }
            }
        }
    }
}

/**
 * How a failure reaches a client.
 *
 * `NotFound` for anything that means "not yours at all", including a rule somebody else owns: a 403
 * on a guessed id is a disclosure about whose rule it is (ADR 0045's reasoning, reapplied).
 */
private fun AutomationService.Failure.toApi(): ApiException = when (this) {
    is AutomationService.Failure.Invalid -> ApiException(ErrorCode.ValidationFailed, "That automation isn't valid.", reason = reason)
    is AutomationService.Failure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that.", reason = reason)
    AutomationService.Failure.NotFound -> ApiException(ErrorCode.NotFound, "That automation isn't here.", reason = AutomationReasons.NOT_FOUND)
    is AutomationService.Failure.Conflict -> ApiException(ErrorCode.Conflict, "That automation changed since you read it.", reason = reason)
}

private val automationJson = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = false
}

private fun <T> decodeAutomation(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    automationJson.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    // An unknown trigger, condition or action lands here, which is the point of a typed document: a
    // rule Cirava does not understand is refused rather than stored and silently never fired.
    throw ApiException(ErrorCode.ValidationFailed, "That automation isn't one this server understands.", reason = AutomationReasons.MALFORMED)
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "That automation isn't valid.", reason = AutomationReasons.MALFORMED)
}
