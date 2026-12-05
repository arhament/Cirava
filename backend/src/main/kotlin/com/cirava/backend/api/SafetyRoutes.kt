package com.cirava.backend.api

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.sessionId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyWatch
import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.safety.SafetyFailure
import com.cirava.backend.safety.SafetyOutcome
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.EndSafetySessionRequest
import com.cirava.contract.v1.ContactAlertDto
import com.cirava.contract.v1.ContactAlertsResponse
import com.cirava.contract.v1.IncomingContactRequestDto
import com.cirava.contract.v1.IncomingContactRequestsResponse
import com.cirava.contract.v1.RaiseSafetyAlertRequest
import com.cirava.contract.v1.ResolveSafetyAlertRequest
import com.cirava.contract.v1.SafetyAcknowledgementDto
import com.cirava.contract.v1.SafetyAlertDto
import com.cirava.contract.v1.SafetyAlertResponse
import com.cirava.contract.v1.SafetyReasons
import com.cirava.contract.v1.SafetySessionDto
import com.cirava.contract.v1.SafetySessionKinds
import com.cirava.contract.v1.SafetySessionResponse
import com.cirava.contract.v1.AddEmergencyContactRequest
import com.cirava.contract.v1.AnswerEmergencyContactRequest
import com.cirava.contract.v1.EditEmergencyContactRequest
import com.cirava.contract.v1.EmergencyContactDto
import com.cirava.contract.v1.EmergencyContactResponse
import com.cirava.contract.v1.EmergencyContactsResponse
import com.cirava.contract.v1.ReorderEmergencyContactsRequest
import com.cirava.backend.safety.EmergencyContactReasons
import com.cirava.backend.safety.EmergencyContactService
import com.cirava.contract.v1.SafetyStateResponse
import com.cirava.contract.v1.StartSafetySessionRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Safety routes (docs/adr/0045). The real implementation behind `SafetySyncGateway`, which until now
 * had none — every audience delivery honestly read `AwaitingRemoteCapability` and nothing reached
 * anybody else's phone.
 *
 * **No coordinate is accepted or returned by any route here.** A safety record is identifiers, times
 * and states (ADR 0019); where somebody is stays the location cloud's question under its own grant.
 * Nothing here escalates, calls anybody, or decides anything about an emergency.
 *
 * Rate limits are deliberately gentler than the rest of the API in one direction and stricter in
 * another: a person asking for help must never be told to wait, so raising and acknowledging are
 * generous; reading a circle's safety state is bounded like any other read.
 */
fun Route.safetyRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val safety = backend.safety
    val contacts = backend.emergencyContacts

    // Generous on purpose. Somebody in trouble may tap twice, and a retry after a lost response is
    // ordinary; being rate-limited out of asking for help is not a trade this product makes.
    val urgentPolicy = RateLimitPolicy("safety-urgent", 120, Duration.ofMinutes(10))
    val writePolicy = RateLimitPolicy("safety-write", 240, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("safety-read", 300, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        route("/circles/{circleId}/safety") {
            rateLimited(limiter, readPolicy, bySubject) {
                get {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val (found, alerts) = safety.circleSafety(actor.accountId, circleId).unwrap()
                    call.respond(
                        SafetyStateResponse(
                            circleId.toString(),
                            found.map { it.toDto() },
                            alerts.map { it.toDto() },
                            backend.clock.instant()
                        )
                    )
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                /** "Check on me if I haven't confirmed by then." The subject's own act. */
                post("/sessions") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val request = decode(StartSafetySessionRequest.serializer(), call.receiveText())
                    val session = request.toSession(actor.accountId, circleId)
                    val result = safety.startSession(actor.accountId, session).unwrap()
                    call.respond(HttpStatusCode.Created, SafetySessionResponse(result.value.toDto(), backend.clock.instant()))
                }
            }

            rateLimited(limiter, urgentPolicy, bySubject) {
                /** An alert: a missed check-in the device observed, or a request for help. */
                post("/alerts") {
                    val actor = call.actor
                    val circleId = circleParam(call)
                    val request = decode(RaiseSafetyAlertRequest.serializer(), call.receiveText())
                    val alert = request.toAlert(actor.accountId, circleId)
                    val result = safety.raiseAlert(actor.accountId, alert).unwrap()
                    call.respond(HttpStatusCode.Created, SafetyAlertResponse(result.value.toDto(), backend.clock.instant()))
                }
            }
        }

        rateLimited(limiter, writePolicy, bySubject) {
            post("/safety/sessions/{sessionId}") {
                val actor = call.actor
                val request = decode(EndSafetySessionRequest.serializer(), call.receiveText())
                val state = runCatching { SafetySessionState.valueOf(request.state) }.getOrNull()
                if (state == null || !state.isTerminal || state == SafetySessionState.Missed) {
                    // A miss is *observed*, never asked for: a person cannot declare themselves
                    // missed, and letting them would make the word mean nothing.
                    throw ApiException(ErrorCode.ValidationFailed, "A session ends as completed or cancelled.", reason = SafetyReasons.MALFORMED)
                }
                val result = safety.endSession(actor.accountId, sessionParam(call), state).unwrap()
                call.respond(SafetySessionResponse(result.value.toDto(), backend.clock.instant()))
            }
        }

        route("/safety/alerts/{alertId}") {
            rateLimited(limiter, urgentPolicy, bySubject) {
                /** "I have seen this." The audience's act, and the only one they have. */
                post("/acknowledge") {
                    val actor = call.actor
                    val result = safety.acknowledge(actor.accountId, alertParam(call)).unwrap()
                    call.respond(SafetyAlertResponse(result.value.toDto(), backend.clock.instant()))
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                /** The subject says how it ended. Theirs alone. */
                post("/resolve") {
                    val actor = call.actor
                    val request = decode(ResolveSafetyAlertRequest.serializer(), call.receiveText())
                    val resolution = runCatching { SafetyAlertResolution.valueOf(request.resolution) }.getOrNull()
                        ?: throw ApiException(ErrorCode.ValidationFailed, "That is not a resolution.", reason = SafetyReasons.MALFORMED)
                    val result = safety.resolveAlert(actor.accountId, alertParam(call), resolution).unwrap()
                    call.respond(SafetyAlertResponse(result.value.toDto(), backend.clock.instant()))
                }
            }
        }

        // ---- emergency contacts (Phase 18, 18-C) --------------------------------------------
        //
        // Not under `/circles/{circleId}`: a contact list belongs to a person, not a circle. These
        // are the only routes in the API that answer with somebody's phone number, and every one is
        // scoped to `actor.accountId` so there is no path that could read another account's list.
        /** Alerts that reached *me* as somebody's emergency contact (recovery audit R9). */
        rateLimited(limiter, readPolicy, bySubject) {
            get("/safety/contact-alerts") {
                val actor = call.actor
                call.respond(
                    ContactAlertsResponse(
                        contacts.alertsReaching(actor.accountId).map { a ->
                            ContactAlertDto(
                                alertId = a.id.value,
                                subjectId = a.subject.value,
                                cause = com.cirava.contract.v1.SafetyCauseWire.name(a.cause),
                                createdAt = a.createdAt,
                                state = a.state.name,
                                resolvedAt = a.resolvedAt
                            )
                        },
                        backend.clock.instant()
                    )
                )
            }
        }

        /** Requests to be somebody's emergency contact that wait for *my* answer (recovery audit R10). */
        rateLimited(limiter, readPolicy, bySubject) {
            get("/safety/contact-requests") {
                val actor = call.actor
                call.respond(
                    IncomingContactRequestsResponse(
                        contacts.pendingRequests(actor.accountId).map { (contactId, ownerId, at) ->
                            IncomingContactRequestDto(contactId.toString(), ownerId.toString(), at)
                        },
                        backend.clock.instant()
                    )
                )
            }
        }

        route("/safety/contacts") {
            rateLimited(limiter, readPolicy, bySubject) {
                get {
                    val actor = call.actor
                    call.respond(
                        EmergencyContactsResponse(
                            contacts = contacts.emailStopped(actor.accountId).let { stopped -> contacts.list(actor.accountId).map { it.toDto(stopped) } },
                            // So the app never offers a channel this deployment has no provider for.
                            smsAvailable = backend.smsAvailable,
                            serverTime = backend.clock.instant(),
                            emailAvailable = contacts.emailAvailable
                        )
                    )
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                post {
                    val actor = call.actor
                    val request = decode(AddEmergencyContactRequest.serializer(), call.receiveText())
                    when (val r = contacts.add(actor.accountId, request.contactId, request.displayName, request.phone, request.email, request.accountId)) {
                        is EmergencyContactService.Outcome.Ok ->
                            call.respond(HttpStatusCode.Created, EmergencyContactResponse(r.value.toDto(), backend.clock.instant()))
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }

                post("/order") {
                    val actor = call.actor
                    val request = decode(ReorderEmergencyContactsRequest.serializer(), call.receiveText())
                    when (val r = contacts.reorder(actor.accountId, request.orderedIds)) {
                        is EmergencyContactService.Outcome.Ok ->
                            call.respond(EmergencyContactsResponse(contacts.emailStopped(actor.accountId).let { s -> r.value.map { it.toDto(s) } }, backend.smsAvailable, backend.clock.instant(), contacts.emailAvailable))
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }

                post("/{contactId}") {
                    val actor = call.actor
                    val request = decode(EditEmergencyContactRequest.serializer(), call.receiveText())
                    val id = call.parameters["contactId"] ?: ""
                    when (val r = contacts.edit(actor.accountId, id, request.displayName, request.phone, request.email)) {
                        is EmergencyContactService.Outcome.Ok ->
                            call.respond(EmergencyContactResponse(r.value.toDto(), backend.clock.instant()))
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }

                delete("/{contactId}") {
                    val actor = call.actor
                    when (val r = contacts.remove(actor.accountId, call.parameters["contactId"] ?: "")) {
                        is EmergencyContactService.Outcome.Ok -> call.respond(HttpStatusCode.NoContent)
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }

                /** Ask a contact who uses Cirava to confirm. Only the owner may ask. */
                post("/{contactId}/verify") {
                    val actor = call.actor
                    when (val r = contacts.requestVerification(actor.accountId, call.parameters["contactId"] ?: "")) {
                        is EmergencyContactService.Outcome.Ok ->
                            call.respond(EmergencyContactResponse(r.value.toDto(), backend.clock.instant()))
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }

                /**
                 * The contact's own answer, sent by **them**, naming whose list it is.
                 *
                 * The actor here is the contact, not the owner — which is the whole point of
                 * verification, and why the service checks the linked account rather than the caller's
                 * ownership of the row.
                 */
                post("/{contactId}/answer") {
                    val actor = call.actor
                    val request = decode(AnswerEmergencyContactRequest.serializer(), call.receiveText())
                    val owner = uuid(request.ownerId)
                        ?: throw ApiException(ErrorCode.NotFound, "That contact isn't here.", reason = EmergencyContactReasons.NOT_FOUND)
                    when (val r = contacts.answerVerification(actor.accountId, owner, call.parameters["contactId"] ?: "", request.accept)) {
                        is EmergencyContactService.Outcome.Ok ->
                            // The answer goes to the *contact*, so what the owner wrote down about them -- the
                            // number and address in the owner's list -- is not part of it (recovery audit R12).
                            call.respond(EmergencyContactResponse(r.value.toDto().copy(phone = null, email = null), backend.clock.instant()))
                        is EmergencyContactService.Outcome.Refused -> throw r.failure.toApi()
                    }
                }
            }
        }
    }
}

private fun com.cirava.app.domain.safety.EmergencyContact.toDto(stopped: Set<String> = emptySet()) = EmergencyContactDto(
    contactId = id.value,
    accountId = account?.value,
    displayName = displayName,
    phone = phone,
    email = email,
    position = position,
    verification = verification.name,
    verifiedAt = verifiedAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    emailStopped = id.value in stopped
)

/**
 * How a contact failure reaches a client.
 *
 * `NotFound` for anything that means "not yours", including somebody else's contact: a 403 on a
 * guessed id confirms the id exists and whose it is, which ADR 0045 already settled for conversations
 * and which matters more here — the row would be a person's phone number.
 */
private fun EmergencyContactService.Failure.toApi(): ApiException = when (this) {
    is EmergencyContactService.Failure.Invalid -> ApiException(ErrorCode.ValidationFailed, message, reason = reason)
    EmergencyContactService.Failure.NotFound -> ApiException(ErrorCode.NotFound, "That contact isn't here.", reason = EmergencyContactReasons.NOT_FOUND)
    is EmergencyContactService.Failure.TooMany -> ApiException(
        ErrorCode.ValidationFailed, "You can have up to $max emergency contacts.", reason = EmergencyContactReasons.TOO_MANY
    )
}

// ---- parameters --------------------------------------------------------------------------------

private fun circleParam(call: ApplicationCall): UUID =
    uuid(call.parameters["circleId"]) ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)

private fun sessionParam(call: ApplicationCall): UUID =
    uuid(call.parameters["sessionId"]) ?: throw ApiException(ErrorCode.NotFound, "That isn't here.", reason = SafetyReasons.SESSION_NOT_FOUND)

private fun alertParam(call: ApplicationCall): UUID =
    uuid(call.parameters["alertId"]) ?: throw ApiException(ErrorCode.NotFound, "That isn't here.", reason = SafetyReasons.ALERT_NOT_FOUND)

private fun uuid(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }

// ---- outcome mapping ---------------------------------------------------------------------------

private fun <T> SafetyOutcome<T>.unwrap(): T = when (this) {
    is SafetyOutcome.Ok -> value
    is SafetyOutcome.Err -> throw when (val f = failure) {
        is SafetyFailure.NotFound -> ApiException(ErrorCode.NotFound, "That isn't here.", reason = f.reason)
        is SafetyFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
        is SafetyFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that here.", reason = f.reason)
        is SafetyFailure.Conflict -> ApiException(
            ErrorCode.Conflict,
            "That has already moved on. Open it again to see where it stands.",
            reason = f.reason
        )
    }
}

// ---- wire mapping ------------------------------------------------------------------------------

private fun StartSafetySessionRequest.toSession(actor: UUID, circleId: UUID): SafetySession = runCatching {
    SafetySession(
        id = SafetySessionId(sessionId),
        subject = AccountId(actor.toString()),
        audience = CircleId(circleId.toString()),
        kind = if (kind == SafetySessionKinds.JOURNEY) {
            SafetySessionKind.Journey(journeyLabel ?: throw IllegalArgumentException("a journey needs a label"))
        } else {
            SafetySessionKind.CheckIn
        },
        note = note,
        createdAt = createdAt,
        expectedUntil = expectedUntil,
        // Bound to locals: these are properties of a class in another module, so Kotlin will not
        // smart-cast them even inside a null check.
        watching = run {
            val place = destinationPlaceId
            val trip = tripId
            when {
                place != null && trip != null ->
                    // Refused rather than picking one. A session with two ideas of "arrived" would
                    // end on whichever answered first, which is not what either of them asked for.
                    throw IllegalArgumentException("a session watches a place or a trip, not both")
                place != null -> SafetyWatch.ArrivingAtPlace(place)
                trip != null -> SafetyWatch.Trip(trip)
                else -> null
            }
        }
    )
}.getOrElse {
    // The domain's own `require`s are the validation. Reporting them as a 400 keeps one definition of
    // what a valid session is, rather than a second copy of it here that could drift.
    throw ApiException(ErrorCode.ValidationFailed, it.message ?: "That session is not valid.", reason = SafetyReasons.MALFORMED)
}

private fun RaiseSafetyAlertRequest.toAlert(actor: UUID, circleId: UUID): SafetyAlert = runCatching {
    SafetyAlert(
        id = SafetyAlertId(alertId),
        subject = AccountId(actor.toString()),
        audience = CircleId(circleId.toString()),
        // Unknown, or a session-bound cause without its session, is refused -- the old parser read
        // anything it did not recognise as a request for help.
        cause = com.cirava.contract.v1.SafetyCauseWire.parse(cause, sessionId)
            ?: throw IllegalArgumentException("not a cause this server accepts, or missing its session"),
        createdAt = createdAt,
        state = SafetyAlertState.Open
    )
}.getOrElse {
    throw ApiException(ErrorCode.ValidationFailed, it.message ?: "That alert is not valid.", reason = SafetyReasons.MALFORMED)
}

private fun SafetySession.toDto() = SafetySessionDto(
    sessionId = id.value,
    subjectId = subject.value,
    circleId = audience.value,
    kind = if (kind is SafetySessionKind.Journey) SafetySessionKinds.JOURNEY else SafetySessionKinds.CHECK_IN,
    journeyLabel = (kind as? SafetySessionKind.Journey)?.destinationLabel,
    note = note,
    createdAt = createdAt,
    expectedUntil = expectedUntil,
    state = state.name,
    endedAt = endedAt,
    missedObservedAt = missedObservedAt
)

private fun SafetyAlert.toDto() = SafetyAlertDto(
    alertId = id.value,
    subjectId = subject.value,
    circleId = audience.value,
    cause = com.cirava.contract.v1.SafetyCauseWire.name(cause),
    sessionId = cause.sessionId?.value,
    createdAt = createdAt,
    state = state.name,
    resolvedAt = resolvedAt,
    resolution = resolution?.name,
    acknowledgements = acknowledgements.map { SafetyAcknowledgementDto(it.by.value, it.at) },
    deliveries = deliveries.entries.associate { (who, status) -> who.value to status.name }
)

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}
