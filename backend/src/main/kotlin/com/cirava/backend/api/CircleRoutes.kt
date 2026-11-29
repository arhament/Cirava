package com.cirava.backend.api

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.Role
import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.circles.CircleService
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CircleDto
import com.cirava.contract.v1.CircleEventDto
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.CircleView
import com.cirava.contract.v1.CirclesSnapshot
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationDto
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.MembershipDto
import com.cirava.contract.v1.RenameCircleRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.util.UUID

/**
 * Circle routes (docs/adr/0034). Every mutation is authenticated, idempotent under
 * the actor's `Idempotency-Key`, decided by the shared evaluator over database rows,
 * and answered with the circle as the caller now sees it. Failures travel in the one
 * envelope with a prefixed `reason` the client maps back onto `CircleError` exactly.
 */
private val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true }

fun Route.circleRoutes(backend: Backend) {
    val circles = backend.circles
    val sessions = backend.sessions
    val store = backend.idempotency
    val limiter = backend.rateLimiter
    val writes = RateLimitPolicy("circles-write", 120, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/circles") {
            get {
                val actor = call.actor
                call.respond(CirclesSnapshot(circles.snapshot(actor.accountId).map { it.toDto() }, backend.clock.instant()))
            }
            get("/{circleId}") {
                val actor = call.actor
                val id = uuid(call.parameters["circleId"]) ?: throw notFound()
                val view = circles.viewOf(actor.accountId, id) ?: throw notFound()
                call.respond(CircleMutationResponse(view.toDto()))
            }

            rateLimited(limiter, writes, bySubject) {
                post {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    call.mutation(store, actor.accountId, CreateCircleRequest.serializer(), HttpStatusCode.Created) { request ->
                        val kind = when (request.kind) {
                            "Permanent" -> CircleKind.Permanent
                            "Temporary" -> CircleKind.Temporary(request.expiresAt ?: throw ApiException(ErrorCode.ValidationFailed, "A temporary circle needs an end.", reason = CircleReasons.INVALID_INPUT))
                            else -> throw ApiException(ErrorCode.ValidationFailed, "kind must be Permanent or Temporary.", reason = CircleReasons.INVALID_INPUT)
                        }
                        // The key is required and validated by mutation() before this runs.
                        val key = call.request.headers["Idempotency-Key"]?.trim()
                        val id = key?.let { UUID.nameUUIDFromBytes("circle-create:${actor.accountId}:$it".toByteArray()) }
                        circles.create(actor.accountId, request.displayName, kind, requestedId = id).unwrap().toDto()
                    }
                }
                post("/{circleId}/rename") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = uuid(call.parameters["circleId"]) ?: throw notFound()
                    call.mutation(store, actor.accountId, RenameCircleRequest.serializer()) { request -> circles.rename(actor.accountId, id, request.displayName).unwrap().toDto() }
                }
                post("/{circleId}/dissolve") {
                    val actor = call.actor
                    val id = uuid(call.parameters["circleId"]) ?: throw notFound()
                    call.mutation<Unit>(store, actor.accountId, null) { _ -> circles.dissolve(actor.accountId, id).unwrap().toDto() }
                }
                post("/{circleId}/leave") {
                    val actor = call.actor
                    val id = uuid(call.parameters["circleId"]) ?: throw notFound()
                    call.mutation<Unit>(store, actor.accountId, null) { _ ->
                        val view = circles.leave(actor.accountId, id).unwrap().toDto()
                        membershipEnded(backend, id, actor.accountId)
                        view
                    }
                }
                post("/{circleId}/members/{accountId}/confirm") {
                    val actor = call.actor
                    val (id, target) = pair(call) ?: throw notFound()
                    call.mutation<Unit>(store, actor.accountId, null) { _ -> circles.confirm(actor.accountId, id, target).unwrap().toDto() }
                }
                post("/{circleId}/members/{accountId}/remove") {
                    val actor = call.actor
                    val (id, target) = pair(call) ?: throw notFound()
                    call.mutation<Unit>(store, actor.accountId, null) { _ ->
                        val view = circles.remove(actor.accountId, id, target).unwrap().toDto()
                        membershipEnded(backend, id, target)
                        view
                    }
                }
                post("/{circleId}/members/{accountId}/role") {
                    val actor = call.actor
                    val (id, target) = pair(call) ?: throw notFound()
                    call.mutation(store, actor.accountId, ChangeRoleRequest.serializer()) { request ->
                        val role = Role.entries.firstOrNull { it.name == request.role } ?: throw ApiException(ErrorCode.ValidationFailed, "role must be Admin or Member.", reason = CircleReasons.INVALID_INPUT)
                        circles.changeRole(actor.accountId, id, target, role).unwrap().toDto()
                    }
                }
                post("/{circleId}/members/{accountId}/transfer-ownership") {
                    val actor = call.actor
                    val (id, target) = pair(call) ?: throw notFound()
                    call.mutation<Unit>(store, actor.accountId, null) { _ -> circles.transferOwnership(actor.accountId, id, target).unwrap().toDto() }
                }
                post("/{circleId}/invitations") {
                    val actor = call.actor
                    val id = uuid(call.parameters["circleId"]) ?: throw notFound()
                    val body = call.receiveText()
                    val request = decode(CreateInvitationRequest.serializer(), body)
                    call.idempotently(store, actor.accountId.toString(), body) {
                        val recipient = request.recipientAccountId?.let { uuid(it) ?: throw ApiException(ErrorCode.ValidationFailed, "That person does not have a Cirava account.", reason = CircleReasons.INVALID_INPUT) }
                        val validFor = request.validForSeconds?.let { Duration.ofSeconds(it) } ?: CircleService.DEFAULT_VALIDITY
                        val created = circles.invite(actor.accountId, id, recipient, validFor).unwrap()
                        IdempotentResult(HttpStatusCode.Created, json.encodeToString(CreateInvitationResponse.serializer(), CreateInvitationResponse(created.invitation.toDto(), created.token, created.view.toDto())))
                    }
                }
            }
        }

        rateLimited(limiter, writes, bySubject) {
            route("/invitations") {
                post("/accept") {
                    val actor = call.actor
                    call.mutation(store, actor.accountId, InvitationTokenRequest.serializer()) { request -> circles.accept(actor.accountId, request.token.trim()).unwrap().toDto() }
                }
                post("/decline") {
                    val actor = call.actor
                    val body = call.receiveText()
                    val request = decode(InvitationTokenRequest.serializer(), body)
                    call.idempotently(store, actor.accountId.toString(), body) {
                        circles.decline(actor.accountId, request.token.trim()).unwrap()
                        IdempotentResult(HttpStatusCode.NoContent, "")
                    }
                }
                delete("/{invitationId}") {
                    val actor = call.actor
                    val id = uuid(call.parameters["invitationId"]) ?: throw notFound()
                    call.respond(CircleMutationResponse(circles.revoke(actor.accountId, id).unwrap().toDto()))
                }
            }
        }
    }
}

/** Reads the body once, decodes it strictly, and runs the operation under the actor-scoped idempotency key. */
private suspend fun <T> ApplicationCall.mutation(store: IdempotencyStore, actor: UUID, serializer: KSerializer<T>?, status: HttpStatusCode = HttpStatusCode.OK, operation: suspend (T) -> CircleView) {
    val body = receiveText()
    @Suppress("UNCHECKED_CAST")
    val request: T = if (serializer == null) Unit as T else decode(serializer, body)
    idempotently(store, actor.toString(), body) {
        IdempotentResult(status, json.encodeToString(CircleMutationResponse.serializer(), CircleMutationResponse(operation(request))))
    }
}

private fun <T> decode(serializer: KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
}

private fun uuid(text: String?): UUID? = text?.let { runCatching { UUID.fromString(it) }.getOrNull() }
private fun pair(call: ApplicationCall): Pair<UUID, UUID>? {
    val a = uuid(call.parameters["circleId"]) ?: return null
    val b = uuid(call.parameters["accountId"]) ?: return null
    return a to b
}
private fun notFound() = ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)

/** The client maps these back onto `CircleError` one-to-one; nothing about other people leaks in the wording. */
private fun <T> CircleOutcome<T>.unwrap(): T = when (this) {
    is CircleOutcome.Ok -> value
    is CircleOutcome.Err -> throw when (val e = error) {
        is CircleError.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that in this circle.", reason = CircleReasons.DENIED_PREFIX + e.reason.name)
        CircleError.CircleNotFound -> ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
        CircleError.MembershipNotFound -> ApiException(ErrorCode.NotFound, "That person is not in this circle.", reason = CircleReasons.MEMBERSHIP_NOT_FOUND)
        CircleError.GrantNotFound -> ApiException(ErrorCode.NotFound, "There is no such grant.", reason = CircleReasons.MEMBERSHIP_NOT_FOUND)
        is CircleError.InvitationRejected -> ApiException(
            if (e.reason == InvitationRejection.NotFound) ErrorCode.NotFound else ErrorCode.Conflict,
            "That invitation can't be used.", reason = CircleReasons.INVITATION_PREFIX + e.reason.name
        )
        is CircleError.InvalidMembershipTransition -> ApiException(ErrorCode.Conflict, "That change isn't possible right now.", reason = CircleReasons.MEMBERSHIP_TRANSITION_PREFIX + e.from.name + ">" + e.to.name)
        is CircleError.InvalidInvitationTransition -> ApiException(ErrorCode.Conflict, "That invitation can't change any more.", reason = CircleReasons.INVITATION_TRANSITION_PREFIX + e.from.name + ">" + e.to.name)
        is CircleError.InvalidInput -> ApiException(ErrorCode.ValidationFailed, e.message, reason = CircleReasons.INVALID_INPUT)
        // A client-side state only; the server never produces it.
        CircleError.Unavailable -> ApiException(ErrorCode.Unavailable, "Please try again in a moment.", retryAfterSeconds = 5)
    }
}

private fun CircleService.View.toDto() = CircleView(
    circle = CircleDto(
        circleId = circle.id.value, displayName = circle.displayName,
        kind = if (circle.kind is CircleKind.Temporary) "Temporary" else "Permanent",
        expiresAt = (circle.kind as? CircleKind.Temporary)?.expiresAt,
        createdBy = circle.createdBy.value, createdAt = circle.createdAt, lifecycle = circle.lifecycle.name
    ),
    memberships = memberships.map { MembershipDto(it.circleId.value, it.accountId.value, it.role.name, it.state.name, it.since, it.updatedAt) },
    invitations = invitations.map { it.toDto() },
    events = events.map { CircleEventDto(it.id.toString(), it.circleId.toString(), it.kind, it.actor?.toString(), it.at, it.member?.toString(), it.invitationId?.toString(), it.roleFrom?.name, it.roleTo?.name, it.membershipState?.name) }
)

private fun com.cirava.backend.circles.InvitationRow.toDto() = InvitationDto(id.toString(), circleId.toString(), inviter.toString(), recipient?.toString(), createdAt, expiresAt, state.name, maxUses, uses)

/**
 * What stops belonging to somebody when their membership ends (docs/adr/0046, §53).
 *
 * `PlannerService.onMemberLeft` and `AutomationService.onMembershipEnded` were both written, both
 * tested, and neither had a production caller — the same shape as the automation engine having no
 * fact source. The visible consequence was that a person who left a circle kept a rule listed as
 * **enabled** which could never fire again: every fact in that circle is about somebody else, so the
 * history filled up with `WrongSubject` and the rule looked healthy. Found by the two-device gate.
 *
 * Deliberately **disabled rather than deleted**: somebody who comes back should find their rules
 * where they left them, and a rule about somebody who left should stop acting rather than vanish
 * without explanation. Failures are logged and swallowed — a person must be able to leave a circle
 * even if the tidying up cannot be done.
 */
private suspend fun membershipEnded(backend: Backend, circleId: java.util.UUID, accountId: java.util.UUID) {
    runCatching { backend.automations.onMembershipEnded(circleId, accountId) }
        .onFailure { org.slf4j.LoggerFactory.getLogger("CircleRoutes").info("circle.membership_ended.automations_failed reason={}", it::class.simpleName) }
    runCatching { backend.planner.onMemberLeft(circleId, accountId) }
        .onFailure { org.slf4j.LoggerFactory.getLogger("CircleRoutes").info("circle.membership_ended.planner_failed reason={}", it::class.simpleName) }
}
