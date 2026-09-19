package com.cirava.backend.auth

import com.cirava.backend.api.ActorKeyAttribute
import com.cirava.backend.api.ApiException
import com.cirava.backend.api.ErrorCode
import com.cirava.backend.sessions.Actor
import com.cirava.backend.sessions.Authentication
import com.cirava.backend.sessions.SessionService
import com.cirava.contract.v1.WireReasons
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.request.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.util.AttributeKey

/**
 * Bearer session authentication (docs/adr/0033). A protected route sits under
 * `authenticated(sessions) { … }`; before any handler runs the access token is
 * resolved against the sessions table and the [Actor] is attached to the call. There
 * is no other way to learn who is calling: handlers read [actor], never a body field.
 */
val ActorAttribute = AttributeKey<Actor>("cirava.actor.principal")

val ApplicationCall.actor: Actor
    get() = attributes.getOrNull(ActorAttribute) ?: throw ApiException(ErrorCode.Unauthorized, "Sign in to continue.")

class SessionAuthConfig { lateinit var sessions: SessionService }

val SessionAuthPlugin = createRouteScopedPlugin("CiravaSessionAuth", ::SessionAuthConfig) {
    onCall { call ->
        val header = call.request.header(HttpHeaders.Authorization)
            ?: throw ApiException(ErrorCode.Unauthorized, "Sign in to continue.")
        val token = header.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
            ?: throw ApiException(ErrorCode.Unauthorized, "Sign in to continue.")
        when (val outcome = pluginConfig.sessions.authenticate(token)) {
            is Authentication.Valid -> {
                call.attributes.put(ActorAttribute, outcome.actor)
                call.attributes.put(ActorKeyAttribute, outcome.actor.accountId.toString())
            }
            is Authentication.Invalid -> throw ApiException(ErrorCode.Unauthorized, message(outcome.reason), reason = outcome.reason)
        }
    }
}

private fun message(reason: String?) = when (reason) {
    WireReasons.SESSION_EXPIRED -> "Your session needs refreshing."
    WireReasons.SESSION_REVOKED -> "This session was signed out."
    WireReasons.ACCOUNT_LOCKED -> "This account is paused."
    WireReasons.ACCOUNT_PENDING_DELETION -> "This account is scheduled for deletion."
    else -> "Sign in to continue."
}

fun Route.authenticated(sessions: SessionService, build: Route.() -> Unit): Route {
    // A fresh selector per call: Ktor reuses a child whose selector is equal, and a plugin cannot be installed twice on it.
    val route = createChild(AuthRouteSelector())
    route.install(SessionAuthPlugin) { this.sessions = sessions }
    route.build()
    return route
}

private class AuthRouteSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
    override fun toString() = "(authenticated)"
}
