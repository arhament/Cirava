package com.cirava.backend.api

import com.cirava.backend.infrastructure.sha256Hex
import com.cirava.backend.persistence.RedisStore
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import java.time.Duration

/**
 * Request-shaped protections that every route gets before any handler runs
 * (docs/adr/0032): a body size ceiling and Redis-backed rate limits keyed by an
 * explicit subject — the authenticated account when there is one, the client address
 * otherwise. Limits fail *open* on a Redis outage only for reads; writes fail closed,
 * because an attacker's best moment is a degraded dependency.
 */
class RateLimitPolicy(val name: String, val limit: Long, val window: Duration, val failClosed: Boolean = true) {
    init { require(limit >= 1 && !window.isZero && !window.isNegative) }
}

class RateLimiter(private val redis: RedisStore) {
    /** Throws [ApiException] `RateLimited` past the limit; the subject is never logged. */
    suspend fun check(policy: RateLimitPolicy, subject: String) {
        val key = "rl:${policy.name}:${sha256Hex(subject).take(32)}"
        val count = try {
            redis.countInWindow(key, policy.window)
        } catch (t: Throwable) {
            if (policy.failClosed) throw ApiException(ErrorCode.Unavailable, "Please try again in a moment.", retryAfterSeconds = 5, cause = t)
            return
        }
        if (count > policy.limit) {
            val ttl = runCatching { redis.ttlMillis(key) }.getOrDefault(policy.window.toMillis())
            throw ApiException(ErrorCode.RateLimited, "Too many requests. Please slow down.", retryAfterSeconds = maxOf(1, ttl / 1000 + 1))
        }
    }
}

/**
 * The client's address as a rate-limit subject, never for anything else. Behind the
 * platform proxy the trustworthy entry of `X-Forwarded-For` is the **last** one (the
 * proxy appends the peer it saw; anything before it was supplied by the client). Off a
 * proxy the header is ignored entirely, otherwise a client could pick its own bucket.
 */
fun ApplicationCall.clientAddress(trustProxy: Boolean): String {
    if (trustProxy) {
        request.header("X-Forwarded-For")?.split(',')?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return request.origin.remoteHost
}

class RateLimitConfig {
    lateinit var limiter: RateLimiter
    lateinit var policy: RateLimitPolicy
    /** How to name the caller: the client address for anonymous routes, the account id for authenticated ones. */
    lateinit var subject: (ApplicationCall) -> String
}

/** A route-scoped plugin: `rateLimited(limiter, policy) { post("/x") { … } }`. */
val RateLimitPlugin = createRouteScopedPlugin("CiravaRateLimit", ::RateLimitConfig) {
    onCall { call -> pluginConfig.limiter.check(pluginConfig.policy, pluginConfig.subject(call)) }
}

fun Route.rateLimited(limiter: RateLimiter, policy: RateLimitPolicy, subject: (ApplicationCall) -> String, build: Route.() -> Unit): Route {
    val route = createChild(GuardRouteSelector("rateLimit:${policy.name}"))
    route.install(RateLimitPlugin) { this.limiter = limiter; this.policy = policy; this.subject = subject }
    route.build()
    return route
}

/** A selector that matches nothing of the path: the child route only adds a plugin. */
private class GuardRouteSelector(private val label: String) : io.ktor.server.routing.RouteSelector() {
    override suspend fun evaluate(context: io.ktor.server.routing.RoutingResolveContext, segmentIndex: Int) = io.ktor.server.routing.RouteSelectorEvaluation.Transparent
    override fun toString() = "($label)"
}

class BodyLimitConfig { var maxBytes: Long = 256 * 1024 }

/** Refuses a declared body over the ceiling before it is read; a missing length is bounded by the engine's own limit. */
val BodyLimitPlugin = createRouteScopedPlugin("CiravaBodyLimit", ::BodyLimitConfig) {
    onCall { call ->
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > pluginConfig.maxBytes) {
            throw ApiException(ErrorCode.PayloadTooLarge, "The request is too large.")
        }
    }
}

/** The routing call's account subject once authentication exists (11c); until then, never set. */
val RoutingCall.actorKey: String? get() = attributes.getOrNull(ActorKeyAttribute)
val ActorKeyAttribute = io.ktor.util.AttributeKey<String>("cirava.actor")
