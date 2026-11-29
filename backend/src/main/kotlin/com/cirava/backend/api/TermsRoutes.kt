package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.trust.TermsService
import com.cirava.contract.v1.AcceptTermsRequest
import com.cirava.contract.v1.TermsReasons
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.util.UUID

/**
 * Terms of use (2026-11-29). `GET /terms` is public (which version is current and where to read it); the person's
 * own state and their acceptance are behind sign-in.
 */
fun Route.termsRoutes(backend: Backend) {
    val terms = backend.terms
    val limiter = backend.rateLimiter
    val reads = RateLimitPolicy("terms-read", 240, Duration.ofMinutes(10), failClosed = false)
    val writes = RateLimitPolicy("terms-accept", 30, Duration.ofHours(1))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }
    val json = Json { ignoreUnknownKeys = false }

    get("/terms") { call.respond(terms.info()) }

    authenticated(backend.sessions) {
        rateLimited(limiter, reads, bySubject) {
            get("/account/terms") { call.respond(terms.status(call.actor.accountId)) }
        }
        rateLimited(limiter, writes, bySubject) {
            post("/account/terms/accept") {
                val request = try {
                    json.decodeFromString(AcceptTermsRequest.serializer(), call.receiveText())
                } catch (e: SerializationException) {
                    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                } catch (e: IllegalArgumentException) {
                    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                }
                when (val outcome = terms.accept(call.actor.accountId, request.version)) {
                    is TermsService.Outcome.Accepted -> call.respond(outcome.status)
                    is TermsService.Outcome.NotCurrent -> throw ApiException(
                        ErrorCode.Conflict, "These terms have been updated. Read the current version to accept it.", reason = TermsReasons.TERMS_VERSION_UNKNOWN
                    )
                }
            }
        }
    }
}

/** The refusal for new content without the current terms. Says nothing about anybody else. */
fun termsRequired(): ApiException =
    ApiException(ErrorCode.Forbidden, "Accept the terms of use to post. You can still read, use safety features and manage your data.", reason = TermsReasons.TERMS_NOT_ACCEPTED)

/** Call first in any route that creates content others can see. Always passes while enforcement is off. */
suspend fun Backend.requireTerms(account: UUID) {
    if (!terms.allows(account)) throw termsRequired()
}
