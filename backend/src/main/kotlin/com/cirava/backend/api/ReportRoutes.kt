package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.trust.ReportService
import com.cirava.contract.v1.SubmitReportRequest
import com.cirava.contract.v1.TrustReasons
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration

/**
 * Reporting (2026-11-29). One write and nothing to read back: a reporter gets a receipt, nobody gets anybody else's
 * report. Never gated by the terms of use (a person must always be able to protect themselves).
 */
fun Route.reportRoutes(backend: Backend) {
    val reports = backend.reports
    val limiter = backend.rateLimiter
    // Generous for a person in trouble, tight for somebody using reports as a weapon; one open report per thing on top.
    val hourly = RateLimitPolicy("report-submit", 20, Duration.ofHours(1))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }
    val json = Json { ignoreUnknownKeys = false }

    authenticated(backend.sessions) {
        rateLimited(limiter, hourly, bySubject) {
                post("/reports") {
                    val request = try {
                        json.decodeFromString(SubmitReportRequest.serializer(), call.receiveText())
                    } catch (e: SerializationException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    } catch (e: IllegalArgumentException) {
                        throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
                    }
                    when (val outcome = reports.submit(call.actor.accountId, request)) {
                        is ReportService.Outcome.Ok -> call.respond(if (outcome.receipt.alreadyReceived) HttpStatusCode.OK else HttpStatusCode.Created, outcome.receipt)
                        is ReportService.Outcome.Invalid -> throw ApiException(ErrorCode.ValidationFailed, outcome.message, reason = TrustReasons.REPORT_INVALID)
                        ReportService.Outcome.NotFound -> throw ApiException(ErrorCode.NotFound, "That isn't available to report.", reason = TrustReasons.REPORT_TARGET_NOT_FOUND)
                    }
            }
        }
    }
}
