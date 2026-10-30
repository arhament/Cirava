package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.assistant.AssistantFailure
import com.cirava.backend.assistant.AssistantOutcome
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.planner.PlannerFailure
import com.cirava.backend.planner.PlannerOutcome
import com.cirava.contract.v1.AskAssistantRequest
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AssistantReasons
import com.cirava.contract.v1.AssistantStatusResponse
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.PlannerChangeKinds
import com.cirava.contract.v1.TaskResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.SerializationException
import java.time.Duration
import java.util.UUID

/**
 * The assistant (docs/adr/0049). Every question can cost the operator money, so asking is bounded per
 * account far more tightly than any read, and fails closed when the limiter cannot count.
 *
 * Nothing here logs a question, an answer, a label or a card: the service's audit row is the record.
 */
fun Route.assistantRoutes(backend: Backend) {
    val assistant = backend.assistant
    val limiter = backend.rateLimiter
    val askPolicy = RateLimitPolicy("assistant-ask", AssistantLimits.ASKS_PER_HOUR, Duration.ofHours(1))
    val confirmPolicy = RateLimitPolicy("assistant-confirm", 60, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("assistant-read", 120, Duration.ofMinutes(10), failClosed = false)
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(backend.sessions) {
        route("/assistant") {
            rateLimited(limiter, readPolicy, bySubject) {
                /** Whether this deployment has an assistant, so the app offers none it lacks. */
                get("/status") {
                    call.respond(AssistantStatusResponse(available = assistant.available, model = assistant.modelId))
                }
            }
            rateLimited(limiter, askPolicy, bySubject) {
                post("/ask") {
                    val actor = call.actor
                    // Refused before the body is even read: a deployment without a provider has nothing to spend.
                    if (!assistant.available) throw notConfigured()
                    // Plus (docs/adr/0052): every question is paid for. Checked before the body is read too.
                    if (!backend.billing.allows(actor.accountId, com.cirava.contract.v1.PlusFeatures.ASSISTANT)) throw plusRequired()
                    val request = try {
                        json.decodeFromString(AskAssistantRequest.serializer(), call.receiveText())
                    } catch (e: SerializationException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    } catch (e: IllegalArgumentException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    }
                    call.respond(assistant.ask(actor.accountId, request).unwrap())
                }
            }
            rateLimited(limiter, confirmPolicy, bySubject) {
                /** The person's own tap on a proposed task. The only way anything the assistant suggests happens. */
                post("/proposals/{proposalId}/confirm") {
                    val actor = call.actor
                    val id = call.parameters["proposalId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw proposalNotFound()
                    val created = when (val planned = assistant.confirm(actor.accountId, id).unwrap()) {
                        is PlannerOutcome.Ok -> planned.value
                        is PlannerOutcome.Err -> throw when (val f = planned.failure) {
                            is PlannerFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't add tasks in this circle any more.", reason = f.reason)
                            is PlannerFailure.NotFound -> ApiException(ErrorCode.NotFound, "That circle isn't here any more.", reason = f.reason)
                            is PlannerFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
                            PlannerFailure.Stale -> ApiException(ErrorCode.Conflict, "Something changed. Ask again.")
                        }
                    }
                    backend.realtime.publishPlanner(created.circleId, created.recipients, PlannerChangeKinds.TASK, created.value.id.value)
                    call.respond(HttpStatusCode.Created, TaskResponse(created.value.toDto(), backend.clock.instant()))
                }
            }
        }
    }
}

private fun <T> AssistantOutcome<T>.unwrap(): T = when (this) {
    is AssistantOutcome.Ok -> value
    is AssistantOutcome.Err -> throw when (val f = failure) {
        AssistantFailure.NotConfigured -> notConfigured()
        is AssistantFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message)
        // The same answer as a circle that does not exist: a stranger learns nothing about it.
        AssistantFailure.NotAMember -> ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
        is AssistantFailure.ProviderFailed -> ApiException(
            ErrorCode.Unavailable, "The assistant couldn't answer just now. Please try again in a moment.",
            retryAfterSeconds = 10, reason = AssistantReasons.PROVIDER_FAILED
        )
        AssistantFailure.ProposalNotFound -> proposalNotFound()
    }
}

private fun notConfigured() = ApiException(ErrorCode.Unavailable, "The assistant isn't set up on this server.", reason = AssistantReasons.NOT_CONFIGURED)

private fun proposalNotFound() = ApiException(
    ErrorCode.NotFound, "That suggestion has expired or was already used. Ask again if you still want it.",
    reason = AssistantReasons.PROPOSAL_NOT_FOUND
)

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = false; encodeDefaults = true; explicitNulls = false }
