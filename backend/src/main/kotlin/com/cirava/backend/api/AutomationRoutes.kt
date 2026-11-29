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
import com.cirava.contract.v1.DeviceFactKinds
import com.cirava.contract.v1.FactReasons
import com.cirava.contract.v1.PublishFactRequest
import com.cirava.contract.v1.PublishFactResponse
import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.identity.AccountId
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

    /**
     * Facts are published by a device reacting to the world, not by a person tapping, so the shape of
     * the traffic is different from the other two. The activity classifier's hysteresis already keeps
     * transitions rare — it exists so a rule does not fire per sample — and a geofence evaluator with
     * hysteresis is the same. This ceiling is therefore generous for a phone behaving correctly and
     * still bounds one that is not: a device stuck in a transition loop costs the server a bounded
     * amount, and its own rules stop firing rather than the server slowing down for everybody.
     */
    val factPolicy = RateLimitPolicy("automation-fact", 240, Duration.ofMinutes(10))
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
                    if (request.action.createsContent()) backend.requireTerms(actor.accountId)
                    when (
                        val outcome = automations.create(
                            actor.accountId, request.automationId, request.circleId, request.subjectId,
                            request.trigger, request.conditions, request.action, request.cooldownSeconds,
                            planLimit = if (backend.billing.allows(actor.accountId, com.cirava.contract.v1.PlusFeatures.MORE_AUTOMATIONS)) null
                            else com.cirava.contract.v1.BillingLimits.FREE_AUTOMATIONS
                        )
                    ) {
                        is AutomationService.Outcome.Ok -> call.respond(
                            // A retried create is the rule that already exists, answered 200. Only a
                            // rule actually made is a 201 — the distinction messaging makes for a
                            // resent message, and for the same reason.
                            if (outcome.value.duplicate) HttpStatusCode.OK else HttpStatusCode.Created,
                            AutomationResponseBody(outcome.value.automation, outcome.value.duplicate, backend.clock.instant())
                        )
                        is AutomationService.Outcome.Refused -> throw (outcome.failure as? AutomationService.Failure.Denied)
                            ?.takeIf { it.reason == com.cirava.contract.v1.BillingReasons.PLUS_REQUIRED }?.let { plusRequired() }
                            ?: outcome.failure.toApi()
                    }
                }

                post("/{automationId}") {
                    val actor = call.actor
                    val request = decodeAutomation(UpdateAutomationRequest.serializer(), call.receiveText())
                    if (request.action.createsContent()) backend.requireTerms(actor.accountId)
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

        // ---- the device's own observations (Phase 17, gap C) ----------------------------------
        //
        // Five triggers -- EntersPlace, LeavesPlace, StartsDriving, StopsDriving, BecomesActivity --
        // were modelled, matched by the engine, accepted at creation, and could never fire, because
        // nothing published their facts and there was no endpoint to publish them to. This is that
        // endpoint. The device half observes; the server remains the only thing that decides what a
        // fact means for a rule.
        route("/facts") {
            rateLimited(limiter, factPolicy, bySubject) {
                post {
                    val actor = call.actor
                    val request = decodeAutomation(PublishFactRequest.serializer(), call.receiveText())

                    // The subject is the session's, never the body's. A device that could name its
                    // own subject could fire rules about somebody else's whereabouts.
                    if (request.kind !in DeviceFactKinds.all) {
                        throw ApiException(
                            ErrorCode.Forbidden,
                            "A device can't publish that kind of fact.",
                            reason = FactReasons.KIND_NOT_PUBLISHABLE
                        )
                    }
                    if (request.factId.isBlank() || request.factId.length > 200) {
                        throw ApiException(ErrorCode.ValidationFailed, "That fact isn't valid.", reason = FactReasons.MALFORMED)
                    }
                    val needsReference = request.kind in DeviceFactKinds.needingReference
                    if (needsReference != (request.referenceId != null)) {
                        // A place fact without its place would match every place rule; an activity
                        // fact carrying one is a device sending something it was not asked for.
                        throw ApiException(ErrorCode.ValidationFailed, "That fact isn't valid.", reason = FactReasons.MALFORMED)
                    }

                    // `circleId` is not taken from the body: the server expands the fact over the
                    // subject's *Active* memberships, because it is the only side that knows them.
                    val handled = automations.onDeviceFact(
                        ActivityFact(
                            factId = request.factId,
                            kind = enumValueOf<FactKind>(request.kind),
                            subject = AccountId(actor.accountId.toString()),
                            circleId = null,
                            at = request.at,
                            referenceId = request.referenceId
                        )
                    )
                    // Safety consumes the same fact (Phase 18, 18-B). Arriving where you said you
                    // were going ends the check-in that was waiting for it — otherwise the deadline
                    // passes and an alert goes out about somebody who is already home.
                    //
                    // After the automation fan-out, not before: a rule that fires on PlaceEntered
                    // should fire whether or not a safety session was also waiting, and ordering it
                    // this way means a failure here cannot swallow the automation.
                    if (request.kind == DeviceFactKinds.PLACE_ENTERED && request.referenceId != null) {
                        runCatching { backend.safety.onArrivedAtPlace(actor.accountId, request.referenceId!!) }
                            .onFailure {
                                org.slf4j.LoggerFactory.getLogger("FactRoutes")
                                    .info("fact.safety_arrival_failed reason={}", it::class.simpleName)
                            }
                    }
                    call.respond(PublishFactResponse(handled.ran.size, backend.clock.instant()))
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

/** A rule that would post something other people see on its owner's behalf (terms of use, 2026-11-29). */
private fun com.cirava.contract.v1.ActionDto.createsContent(): Boolean =
    this is com.cirava.contract.v1.ActionDto.SendMessage || this is com.cirava.contract.v1.ActionDto.CreateTask || this is com.cirava.contract.v1.ActionDto.Announce
