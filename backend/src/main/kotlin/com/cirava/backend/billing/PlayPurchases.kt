package com.cirava.backend.billing

import com.cirava.backend.push.GoogleServiceAccount
import com.cirava.contract.v1.PurchaseStates
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.Signature
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** One subscription purchase as Google Play reports it. */
data class PlaySubscription(
    /** [PurchaseStates]. */
    val state: String,
    val productIds: List<String>,
    val expiresAt: Instant?,
    val autoRenewing: Boolean,
    val acknowledged: Boolean,
    /** What the app passed as `obfuscatedAccountId` when the purchase was made. */
    val obfuscatedAccountId: String?,
    val linkedPurchaseToken: String?,
    val testPurchase: Boolean
)

/** Play does not know this token, or refuses it: the purchase is not real for this app. */
class PlayRejected(message: String) : Exception(message)

/** Play could not be asked (network, credentials, Google's own failure). Says nothing about the purchase. */
class PlayUnavailable(message: String) : Exception(message)

/**
 * The Google Play Developer API, as far as membership needs it. The production implementation is
 * [GooglePlayPurchases]; tests provide their own, since Play test purchases need a published app.
 */
interface PlayPurchases {
    suspend fun subscription(purchaseToken: String): PlaySubscription
    suspend fun acknowledge(productId: String, purchaseToken: String)
}

/**
 * `purchases.subscriptionsv2.get` and `purchases.subscriptions.acknowledge`, authenticated as a
 * service account the owner grants "View financial data" and "Manage orders" in Play Console.
 * The key is a backend secret from the environment only; nothing here is logged beyond a status.
 */
class GooglePlayPurchases(
    account: GoogleServiceAccount,
    private val http: HttpClient,
    private val packageName: String,
    clock: Clock = Clock.systemUTC(),
    private val baseUrl: String = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
) : PlayPurchases {
    private val tokens = GoogleAccessTokens(account, ANDROID_PUBLISHER_SCOPE, http, clock)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun subscription(purchaseToken: String): PlaySubscription {
        val url = "$baseUrl/${packageName.encodeURLPathPart()}/purchases/subscriptionsv2/tokens/${purchaseToken.encodeURLPathPart()}"
        val response = guarded { http.get(url) { header(HttpHeaders.Authorization, "Bearer ${tokens.get()}") } }
        val status = response.status.value
        val text = runCatching { response.bodyAsText() }.getOrDefault("")
        when {
            status in 200..299 -> return parse(json.parseToJsonElement(text).jsonObject)
            status == 400 || status == 404 || status == 410 -> throw PlayRejected("play answered $status")
            status == 401 -> { tokens.invalidate(); throw PlayUnavailable("play answered 401") }
            else -> throw PlayUnavailable("play answered $status")
        }
    }

    override suspend fun acknowledge(productId: String, purchaseToken: String) {
        val url = "$baseUrl/${packageName.encodeURLPathPart()}/purchases/subscriptions/${productId.encodeURLPathPart()}/tokens/${purchaseToken.encodeURLPathPart()}:acknowledge"
        val response = guarded {
            http.post(url) {
                header(HttpHeaders.Authorization, "Bearer ${tokens.get()}")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
        }
        if (response.status.value !in 200..299) throw PlayUnavailable("acknowledge answered ${response.status.value}")
    }

    private suspend fun <T> guarded(block: suspend () -> T): T = try { block() } catch (e: CancellationException) { throw e } catch (e: PlayUnavailable) { throw e } catch (e: Exception) {
        throw PlayUnavailable("transport: ${e::class.simpleName}")
    }

    companion object {
        const val ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"

        /** The subscriptionsv2 resource, reduced to what an entitlement needs. Unknown fields are ignored. */
        fun parse(o: JsonObject): PlaySubscription {
            val lines = o["lineItems"]?.jsonArray?.mapNotNull { it as? JsonObject } ?: emptyList()
            val expiry = lines.mapNotNull { line -> line["expiryTime"]?.jsonPrimitive?.content?.let { runCatching { Instant.parse(it) }.getOrNull() } }.maxOrNull()
            return PlaySubscription(
                state = state(o["subscriptionState"]?.jsonPrimitive?.content),
                productIds = lines.mapNotNull { it["productId"]?.jsonPrimitive?.content },
                expiresAt = expiry,
                autoRenewing = lines.any { line -> line["autoRenewingPlan"]?.jsonObject?.get("autoRenewEnabled")?.jsonPrimitive?.content == "true" },
                acknowledged = o["acknowledgementState"]?.jsonPrimitive?.content == "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
                obfuscatedAccountId = o["externalAccountIdentifiers"]?.jsonObject?.get("obfuscatedExternalAccountId")?.jsonPrimitive?.content,
                linkedPurchaseToken = o["linkedPurchaseToken"]?.jsonPrimitive?.content,
                testPurchase = o.containsKey("testPurchase")
            )
        }

        fun state(play: String?): String = when (play) {
            "SUBSCRIPTION_STATE_ACTIVE" -> PurchaseStates.ACTIVE
            "SUBSCRIPTION_STATE_IN_GRACE_PERIOD" -> PurchaseStates.IN_GRACE_PERIOD
            "SUBSCRIPTION_STATE_ON_HOLD" -> PurchaseStates.ON_HOLD
            "SUBSCRIPTION_STATE_PAUSED" -> PurchaseStates.PAUSED
            "SUBSCRIPTION_STATE_CANCELED" -> PurchaseStates.CANCELED
            "SUBSCRIPTION_STATE_EXPIRED" -> PurchaseStates.EXPIRED
            "SUBSCRIPTION_STATE_PENDING" -> PurchaseStates.PENDING
            else -> PurchaseStates.UNKNOWN
        }
    }
}

/**
 * OAuth 2.0 access tokens for a Google service account (JWT-bearer grant), cached until shortly
 * before they expire. Same grant as `FcmPushSender`, for a different scope.
 */
class GoogleAccessTokens(
    private val account: GoogleServiceAccount,
    private val scope: String,
    private val http: HttpClient,
    private val clock: Clock
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var cached: Pair<String, Instant>? = null

    fun invalidate() { cached = null }

    suspend fun get(): String = lock.withLock {
        val now = clock.instant()
        cached?.let { (token, expiresAt) -> if (now.isBefore(expiresAt.minus(EARLY_REFRESH))) return@withLock token }
        val response = http.submitForm(account.tokenUri, parameters {
            append("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
            append("assertion", signedJwt(now))
        })
        if (response.status.value !in 200..299) throw PlayUnavailable("token endpoint answered ${response.status.value}")
        val o = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val token = o["access_token"]?.jsonPrimitive?.content ?: throw PlayUnavailable("token endpoint answered without access_token")
        cached = token to now.plusSeconds(o["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L)
        token
    }

    private fun signedJwt(now: Instant): String {
        val header = """{"alg":"RS256","typ":"JWT"}"""
        val claims = buildJsonObject {
            put("iss", account.clientEmail)
            put("scope", scope)
            put("aud", account.tokenUri)
            put("iat", now.epochSecond)
            put("exp", now.plusSeconds(3600).epochSecond)
        }.toString()
        val unsigned = b64(header.toByteArray()) + "." + b64(claims.toByteArray())
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(account.privateKey)
        signer.update(unsigned.toByteArray())
        return unsigned + "." + b64(signer.sign())
    }

    private companion object {
        val EARLY_REFRESH: Duration = Duration.ofSeconds(60)
        fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
