package com.cirava.backend.testing

import com.cirava.backend.Backend
import com.cirava.backend.api.IdempotentResult
import com.cirava.backend.api.RateLimitPolicy
import com.cirava.backend.api.idempotently
import com.cirava.backend.api.rateLimited
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class EchoRequest(val text: String)

@Serializable
data class EchoResponse(val length: Int)

/**
 * Routes that exist only under test, exercising the request plumbing (JSON, errors,
 * idempotency, rate limits) the way a real 11c/11d route will — without inventing a
 * product endpoint to do it.
 */
class TestRoutes(private val backend: Backend, private val limitPolicy: RateLimitPolicy) {
    val idempotentRuns = AtomicInteger()
    val failingRuns = AtomicInteger()

    fun install(root: Route) = root.route("/v1/_test") {
        post("/echo") {
            val body = call.receive<EchoRequest>()
            call.respond(EchoResponse(body.text.length))
        }
        get("/boom") { throw IllegalStateException("internal detail: database password is not here, but a stack trace would be") }
        post("/idem") {
            val body = call.receiveText()
            call.idempotently(backend.idempotency, backend.anonymousSubject(call), body) {
                IdempotentResult(HttpStatusCode.Created, """{"n":${idempotentRuns.incrementAndGet()}}""")
            }
        }
        post("/idem-optional") {
            val body = call.receiveText()
            call.idempotently(backend.idempotency, backend.anonymousSubject(call), body, requireKey = false) {
                IdempotentResult(HttpStatusCode.OK, """{"n":${idempotentRuns.incrementAndGet()}}""")
            }
        }
        post("/idem-fails-once") {
            val body = call.receiveText()
            call.idempotently(backend.idempotency, backend.anonymousSubject(call), body) {
                if (failingRuns.incrementAndGet() == 1) throw IllegalStateException("first attempt dies")
                IdempotentResult(HttpStatusCode.Created, """{"recovered":true}""")
            }
        }
        rateLimited(backend.rateLimiter, limitPolicy, backend.anonymousSubject) {
            get("/limited") { call.respond(EchoResponse(0)) }
        }
    }
}
