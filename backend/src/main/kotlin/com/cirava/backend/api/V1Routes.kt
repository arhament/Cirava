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
    assetLinks(backend)
    route("/v1") {
        get("/meta") { call.respond(MetaResponse(api = "v1", service = backend.config.telemetry.serviceName, realtime = backend.config.location.realtime)) }
        authRoutes(backend)
        circleRoutes(backend)
        pushRoutes(backend)
        locationRoutes(backend)
        routeRoutes(backend)
        tripRoutes(backend)
        plannerRoutes(backend)
        messagingRoutes(backend)
        safetyRoutes(backend)
        drivingRoutes(backend)
        automationRoutes(backend)
        assistantRoutes(backend)
        callRoutes(backend)
        privacyRoutes(backend)
        billingRoutes(backend)
        profileRoutes(backend)
        reportRoutes(backend)
        blockRoutes(backend)
        termsRoutes(backend)
        contactEmailRoutes(backend)
    }
}

/**
 * Digital Asset Links: the statement that lets Android treat this host as the app's
 * passkey origin. Served only when the signing certificates are configured, so a
 * misconfigured deployment answers 404 rather than an empty or wrong statement.
 */
fun Route.assetLinks(backend: Backend) {
    val web = backend.config.auth.webAuthn
    if (web.androidCertSha256.isEmpty()) return
    get("/.well-known/assetlinks.json") {
        call.respond(listOf(AssetLinkStatement(
            relation = listOf("delegate_permission/common.handle_all_urls", "delegate_permission/common.get_login_creds"),
            target = AssetLinkTarget(namespace = "android_app", package_name = web.androidPackage, sha256_cert_fingerprints = web.androidCertSha256)
        )))
    }
}

@Serializable
data class AssetLinkStatement(val relation: List<String>, val target: AssetLinkTarget)

@Serializable
data class AssetLinkTarget(val namespace: String, val package_name: String, val sha256_cert_fingerprints: List<String>)

@Serializable
data class MetaResponse(val api: String, val service: String, /** "websocket" or "poll" (docs/adr/0039). */ val realtime: String = "poll")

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
