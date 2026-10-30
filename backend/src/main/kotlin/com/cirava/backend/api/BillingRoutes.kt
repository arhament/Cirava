package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.billing.BillingService
import com.cirava.contract.v1.BillingReasons
import com.cirava.contract.v1.RegisterPurchaseRequest
import com.cirava.contract.v1.SetFamilyCircleRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64

/**
 * Membership (docs/adr/0052): what this person has, a purchase to verify, the circle a family plan
 * covers, and Play's real-time developer notifications. No route here takes an account id.
 */
fun Route.billingRoutes(backend: Backend) {
    val billing = backend.billing
    val limiter = backend.rateLimiter
    val readPolicy = RateLimitPolicy("billing-read", 120, Duration.ofMinutes(10), failClosed = false)
    val writePolicy = RateLimitPolicy("billing-write", 30, Duration.ofHours(1))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(backend.sessions) {
        route("/billing") {
            rateLimited(limiter, readPolicy, bySubject) {
                get("/entitlements") { call.respond(billing.entitlements(call.actor.accountId)) }
            }
            rateLimited(limiter, writePolicy, bySubject) {
                post("/purchases") {
                    val request = decode(RegisterPurchaseRequest.serializer(), call.receiveText())
                    call.respond(billing.register(call.actor.accountId, request).unwrap())
                }
                put("/family") {
                    val request = decode(SetFamilyCircleRequest.serializer(), call.receiveText())
                    call.respond(billing.setFamilyCircle(call.actor.accountId, request.circleId).unwrap())
                }
            }
        }
    }

    // Play's notifications arrive through a Pub/Sub push subscription whose URL carries a secret
    // only the owner and Pub/Sub know. The body is a prompt, not a fact: the service re-reads Play.
    val rtdnSecret = backend.config.billing.rtdnSecret
    val packageName = backend.config.billing.packageName
    if (rtdnSecret != null) {
        val log = LoggerFactory.getLogger("cirava.billing.rtdn")
        post("/billing/rtdn") {
            val given = call.request.queryParameters["token"].orEmpty()
            if (!MessageDigest.isEqual(given.toByteArray(), rtdnSecret.toByteArray())) throw ApiException(ErrorCode.NotFound, "Not found.")
            val token = runCatching {
                val envelope = Json.parseToJsonElement(call.receiveText()).jsonObject
                val data = envelope["message"]!!.jsonObject["data"]!!.jsonPrimitive.content
                val note = Json.parseToJsonElement(String(Base64.getDecoder().decode(data))).jsonObject
                if (packageName != null && note["packageName"]?.jsonPrimitive?.content != packageName) null
                else note["subscriptionNotification"]?.jsonObject?.get("purchaseToken")?.jsonPrimitive?.content
            }.getOrNull()
            // Anything that is not a subscription notification for this app (a test notification, a
            // one-time product) is acknowledged and dropped: retrying it would change nothing.
            if (token != null) {
                try { billing.refresh(token) } catch (e: com.cirava.backend.billing.PlayUnavailable) {
                    log.warn("billing.rtdn.play_unavailable")
                    throw ApiException(ErrorCode.Unavailable, "Play could not be reached.", retryAfterSeconds = 60)
                }
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private val billingJson = Json { ignoreUnknownKeys = false }

private fun <T> decode(serializer: KSerializer<T>, text: String): T = try {
    billingJson.decodeFromString(serializer, text)
} catch (e: SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.", cause = e)
}

private fun <T> BillingService.Outcome<T>.unwrap(): T = when (this) {
    is BillingService.Outcome.Ok -> value
    is BillingService.Outcome.Refused -> throw when (val f = failure) {
        BillingService.Failure.NotConfigured -> ApiException(ErrorCode.Unavailable, "Purchases are not available on this server yet.", reason = BillingReasons.NOT_CONFIGURED)
        BillingService.Failure.Unavailable -> ApiException(ErrorCode.Unavailable, "Google Play could not be reached. Your purchase is safe; try again in a minute.", retryAfterSeconds = 60, reason = BillingReasons.PROVIDER_UNAVAILABLE)
        is BillingService.Failure.Invalid -> ApiException(ErrorCode.ValidationFailed, "Google Play does not recognise this purchase.", reason = f.reason)
        is BillingService.Failure.Conflict -> ApiException(ErrorCode.Conflict, "This purchase belongs to another account.", reason = f.reason)
        is BillingService.Failure.Denied -> ApiException(ErrorCode.Forbidden, "A family plan can cover a circle you own.", reason = f.reason)
    }
}

/** The refusal a Plus feature gives a person without Plus. Safety features never call this. */
fun plusRequired(): ApiException =
    ApiException(ErrorCode.PaymentRequired, "This is part of Cirava Plus. Safety features are always free.", reason = BillingReasons.PLUS_REQUIRED)
