package com.cirava.backend.api

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.Application
import io.ktor.serialization.ContentConvertException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

/**
 * The one error contract every client can rely on (docs/adr/0032): a stable code, a
 * sentence a person may see, and the request id to quote to support. Never a stack
 * trace, never a driver or provider message, never a hint about whether an account
 * exists.
 */
enum class ErrorCode(val status: HttpStatusCode) {
    Unauthorized(HttpStatusCode.Unauthorized),
    Forbidden(HttpStatusCode.Forbidden),
    NotFound(HttpStatusCode.NotFound),
    Conflict(HttpStatusCode.Conflict),
    ValidationFailed(HttpStatusCode.BadRequest),
    /** A Cirava Plus feature asked for without Plus (docs/adr/0052). Never a safety feature. */
    PaymentRequired(HttpStatusCode.PaymentRequired),
    PayloadTooLarge(HttpStatusCode.PayloadTooLarge),
    RateLimited(HttpStatusCode.TooManyRequests),
    Unavailable(HttpStatusCode.ServiceUnavailable),
    InternalError(HttpStatusCode.InternalServerError)
}

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

/** [reason] is a finer `WireReasons` value for the client's copy; present only where it reveals nothing about anyone else. */
@Serializable
data class ErrorBody(val code: String, val message: String, val requestId: String? = null, val reason: String? = null)

class ApiException(val code: ErrorCode, message: String, val retryAfterSeconds: Long? = null, cause: Throwable? = null, val reason: String? = null) : RuntimeException(message, cause)

fun ApplicationCall.errorEnvelope(code: ErrorCode, message: String, reason: String? = null) = ErrorEnvelope(ErrorBody(code.name, message, callId, reason))

/** Installs the mapping from anything thrown to the envelope. Details stay in the log, keyed by request id. */
fun Application.installErrorContract() {
    val log = LoggerFactory.getLogger("cirava.api.errors")
    install(StatusPages) {
        exception<ApiException> { call, e ->
            e.retryAfterSeconds?.let { call.response.headers.append("Retry-After", it.toString()) }
            call.respond(e.code.status, call.errorEnvelope(e.code, e.message ?: e.code.name, e.reason))
        }
        exception<SerializationException> { call, _ ->
            call.respond(ErrorCode.ValidationFailed.status, call.errorEnvelope(ErrorCode.ValidationFailed, "The request body is not valid."))
        }
        exception<ContentConvertException> { call, _ ->
            call.respond(ErrorCode.ValidationFailed.status, call.errorEnvelope(ErrorCode.ValidationFailed, "The request body is not valid."))
        }
        exception<BadRequestException> { call, _ ->
            call.respond(ErrorCode.ValidationFailed.status, call.errorEnvelope(ErrorCode.ValidationFailed, "The request is not valid."))
        }
        exception<UnsupportedMediaTypeException> { call, _ ->
            call.respond(HttpStatusCode.UnsupportedMediaType, call.errorEnvelope(ErrorCode.ValidationFailed, "Send JSON."))
        }
        // No converter matched the Content-Type, so the body reached the handler untransformed.
        exception<ContentTransformationException> { call, _ ->
            call.respond(HttpStatusCode.UnsupportedMediaType, call.errorEnvelope(ErrorCode.ValidationFailed, "Send JSON."))
        }
        exception<PayloadTooLargeException> { call, _ ->
            call.respond(ErrorCode.PayloadTooLarge.status, call.errorEnvelope(ErrorCode.PayloadTooLarge, "The request is too large."))
        }
        exception<Throwable> { call, t ->
            // The whole cause goes to the log with the request id; the client gets neither the class nor the message.
            if (t.isDatabaseUnavailable()) {
                // The failure drill (Phase 22) showed a database outage answered as 500 — "our bug" — which
                // tells a client not to retry and pages nobody differently. It is a temporary unavailability.
                log.warn("request.unavailable requestId={} path={} reason=database", call.callId, call.request.local.uri)
                call.response.headers.append("Retry-After", "5")
                call.respond(ErrorCode.Unavailable.status, call.errorEnvelope(ErrorCode.Unavailable, "Please try again in a moment."))
                return@exception
            }
            log.error("request.failed requestId={} path={}", call.callId, call.request.local.uri, t)
            call.respond(ErrorCode.InternalError.status, call.errorEnvelope(ErrorCode.InternalError, "Something went wrong on our side."))
        }
        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(status, call.errorEnvelope(ErrorCode.NotFound, "There is nothing at this address."))
        }
        status(HttpStatusCode.MethodNotAllowed) { call, status ->
            call.respond(status, call.errorEnvelope(ErrorCode.NotFound, "There is nothing at this address."))
        }
        status(HttpStatusCode.UnsupportedMediaType) { call, status ->
            call.respond(status, call.errorEnvelope(ErrorCode.ValidationFailed, "Send JSON."))
        }
    }
}

/**
 * The database could not be reached: no connection could be had from the pool, or the connection was
 * lost (SQLSTATE class 08). Anything else stays a 500 — a constraint violation is a bug, not an outage.
 */
internal fun Throwable.isDatabaseUnavailable(): Boolean = generateSequence(this) { it.cause }.take(8).any { e ->
    e is java.sql.SQLTransientConnectionException || (e is java.sql.SQLException && e.sqlState?.startsWith("08") == true)
}
