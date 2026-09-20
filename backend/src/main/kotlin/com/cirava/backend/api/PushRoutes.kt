package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.push.LocalPushSender
import com.cirava.backend.push.PushTokenStore
import com.cirava.contract.v1.PushTokenRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Duration

/**
 * Push registration (docs/adr/0036): a signed-in device tells the server the address
 * its push platform gave it, for this session only. Idempotent by nature (the same
 * token again is the same row), rate-limited per account, and never echoed back.
 */
fun Route.pushRoutes(backend: Backend) {
    val tokens = backend.pushTokens
    val limiter = backend.rateLimiter
    val policy = RateLimitPolicy("push-token", 30, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(backend.sessions) {
        route("/push/token") {
            rateLimited(limiter, policy, bySubject) {
                put {
                    val actor = call.actor
                    val request = call.receive<PushTokenRequest>()
                    when (val r = tokens.register(actor.accountId, actor.sessionId, request.platform, request.token)) {
                        PushTokenStore.Registration.Registered -> call.respond(HttpStatusCode.NoContent)
                        is PushTokenStore.Registration.Invalid -> throw ApiException(ErrorCode.ValidationFailed, "That push registration is not valid.", reason = r.reason)
                    }
                }
            }
            delete {
                val actor = call.actor
                tokens.unregister(actor.sessionId)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }

    // Local profile only: what the developer's backend would have pushed to a token, for the device tests.
    val sink = backend.pushSender as? LocalPushSender
    if (backend.config.profile == BackendConfig.Profile.Local && sink != null) {
        get("/_local/push") {
            val token = call.request.queryParameters["token"]?.trim() ?: throw ApiException(ErrorCode.ValidationFailed, "token is required")
            call.respond(sink.sentTo(token).map { mapOf("eventId" to it.wakeUp.eventId, "targetType" to it.wakeUp.targetType, "targetId" to it.wakeUp.targetId, "at" to it.at.toString()) })
        }
    }
}
