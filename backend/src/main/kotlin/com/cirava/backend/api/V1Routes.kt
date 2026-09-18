package com.cirava.backend.api

import com.cirava.backend.Backend
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/**
 * `/v1` is the contract clients are written against (docs/adr/0032): additive changes
 * only; a breaking change is `/v2` beside it, never a rename. Health lives outside
 * the version because the platform, not a client, reads it.
 */
fun Route.v1Routes(backend: Backend) {
    healthRoutes(backend)
    route("/v1") {
        get("/meta") { call.respond(MetaResponse(api = "v1", service = backend.config.telemetry.serviceName)) }
        // 11c: /v1/accounts, /v1/auth, /v1/devices, /v1/sessions — 11d: /v1/circles, /v1/invitations
    }
}

@Serializable
data class MetaResponse(val api: String, val service: String)

@Serializable
data class HealthResponse(val status: String, val components: Map<String, String> = emptyMap())

/**
 * Liveness: the process answers. Readiness: the dependencies it cannot serve without
 * answer too, each within two seconds. Neither reveals configuration or versions.
 */
fun Route.healthRoutes(backend: Backend) {
    route("/health") {
        get("/live") { call.respond(HealthResponse("ok")) }
        get("/ready") {
            val db = withTimeoutOrNull(2_000) { backend.db.isHealthy() } ?: false
            val redis = withTimeoutOrNull(2_000) { backend.redis.ping() } ?: false
            val components = mapOf("database" to if (db) "ok" else "unavailable", "redis" to if (redis) "ok" else "unavailable")
            if (db && redis) call.respond(HealthResponse("ok", components))
            else call.respond(HttpStatusCode.ServiceUnavailable, HealthResponse("unavailable", components))
        }
    }
}
