package com.cirava.backend.push

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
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
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * A Google service account as Firebase hands it out (`private_key` is PKCS#8 PEM). Parsed
 * once from the secret the environment injects; the key never leaves this object and
 * `toString` says nothing about it.
 */
class GoogleServiceAccount(val projectId: String, val clientEmail: String, val tokenUri: String, val privateKey: PrivateKey) {
    override fun toString() = "GoogleServiceAccount(projectId=$projectId, clientEmail=$clientEmail)"

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): GoogleServiceAccount {
            val o = try { json.parseToJsonElement(text).jsonObject } catch (e: Exception) { throw IllegalArgumentException("service account JSON is not valid", e) }
            fun field(name: String) = o[name]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("service account JSON lacks $name")
            require(o["type"]?.jsonPrimitive?.content == "service_account") { "service account JSON is not of type service_account" }
            return GoogleServiceAccount(field("project_id"), field("client_email"), field("token_uri"), privateKey(field("private_key")))
        }

        private fun privateKey(pem: String): PrivateKey {
            val body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replace(Regex("\\s"), "")
            val der = try { Base64.getDecoder().decode(body) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("private_key is not base64", e) }
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
        }
    }
}

/**
 * Firebase Cloud Messaging over the HTTP v1 API (docs/adr/0036), with the OAuth 2.0
 * service-account grant done here on the JDK's own crypto: a signed JWT is exchanged for
 * a bearer token that is cached until shortly before it expires. Every message is
 * data-only and high priority; its data is exactly [PushWakeUp.toData]. Nothing about a
 * person is in the request, and nothing from the response is logged beyond the status
 * and Google's error code.
 */
class FcmPushSender(
    private val account: GoogleServiceAccount,
    private val http: HttpClient,
    private val clock: Clock = Clock.systemUTC(),
    private val fcmEndpoint: String = "https://fcm.googleapis.com/v1/projects/${account.projectId}/messages:send",
    /** How long the platform may hold a wake-up: an old one is worthless, the phone syncs on open anyway. */
    private val ttl: Duration = Duration.ofHours(1)
) : PushSender {
    private val log = LoggerFactory.getLogger(FcmPushSender::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val tokenLock = Mutex()
    private var cached: Pair<String, Instant>? = null
    override val name = "fcm"

    override suspend fun send(token: String, wakeUp: PushWakeUp): PushSendResult {
        val bearer = try { accessToken() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log.warn("push.fcm.credentials reason={}", e::class.simpleName)
            return PushSendResult.Unavailable("credentials: ${e::class.simpleName}")
        }
        val body = buildJsonObject {
            putJsonObject("message") {
                put("token", token)
                putJsonObject("data") { wakeUp.toData().forEach { (k, v) -> put(k, v) } }
                putJsonObject("android") { put("priority", "high"); put("ttl", "${ttl.seconds}s") }
            }
        }
        val response: HttpResponse = try {
            http.post(fcmEndpoint) {
                header(HttpHeaders.Authorization, "Bearer $bearer")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return PushSendResult.Unavailable("transport: ${e::class.simpleName}")
        }
        val status = response.status.value
        if (status in 200..299) return PushSendResult.Sent
        val error = parseError(runCatching { response.bodyAsText() }.getOrDefault(""))
        log.info("push.fcm status={} code={} fcm={}", status, error.status, error.fcmCode)
        // Only an answer that names the token as the problem forgets it. A 400 or 403 that does not — our own
        // message, our credentials' permissions — is retried and, if it persists, dead-lettered for a person;
        // never turned into the deletion of every address we hold.
        return when {
            status == 404 || error.fcmCode == "UNREGISTERED" -> PushSendResult.DeadToken(error.fcmCode ?: "NOT_FOUND")
            error.fcmCode == "SENDER_ID_MISMATCH" -> PushSendResult.DeadToken(error.fcmCode)
            error.fcmCode == "INVALID_ARGUMENT" && error.tokenAtFault -> PushSendResult.DeadToken(error.fcmCode)
            status == 401 -> { invalidate(); PushSendResult.Unavailable("UNAUTHENTICATED") }
            else -> PushSendResult.Unavailable(error.fcmCode ?: error.status ?: status.toString())
        }
    }

    /** Google's error envelope: the gRPC status, the FCM error code from the details, and whether a BadRequest names the token. */
    private class FcmError(val status: String?, val fcmCode: String?, val tokenAtFault: Boolean)

    private fun parseError(text: String): FcmError = runCatching {
        val error = json.parseToJsonElement(text).jsonObject["error"]?.jsonObject ?: return FcmError(null, null, false)
        val details = error["details"]?.jsonArray?.mapNotNull { it as? JsonObject } ?: emptyList()
        val fcmCode = details.firstNotNullOfOrNull { it["errorCode"]?.jsonPrimitive?.content }
        val fields = details.flatMap { d -> d["fieldViolations"]?.jsonArray?.mapNotNull { (it as? JsonObject)?.get("field")?.jsonPrimitive?.content } ?: emptyList() }
        FcmError(error["status"]?.jsonPrimitive?.content, fcmCode, fields.any { it.endsWith("token") })
    }.getOrDefault(FcmError(null, null, false))

    private fun invalidate() { cached = null }

    private suspend fun accessToken(): String = tokenLock.withLock {
        val now = clock.instant()
        cached?.let { (token, expiresAt) -> if (now.isBefore(expiresAt.minus(EARLY_REFRESH))) return@withLock token }
        val response = http.submitForm(account.tokenUri, parameters {
            append("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
            append("assertion", signedJwt(now))
        })
        check(response.status.value in 200..299) { "token endpoint answered ${response.status.value}" }
        val o = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val token = o["access_token"]?.jsonPrimitive?.content ?: throw IllegalStateException("token endpoint answered without access_token")
        val expiresIn = o["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L
        cached = token to now.plusSeconds(expiresIn)
        token
    }

    /** RS256 JWT for the JWT-bearer grant, scoped to messaging only. */
    internal fun signedJwt(now: Instant): String {
        val header = """{"alg":"RS256","typ":"JWT"}"""
        val claims = buildJsonObject {
            put("iss", account.clientEmail)
            put("scope", SCOPE)
            put("aud", account.tokenUri)
            put("iat", now.epochSecond)
            put("exp", now.plusSeconds(ASSERTION_LIFETIME_SECONDS).epochSecond)
        }.toString()
        val unsigned = b64(header.toByteArray()) + "." + b64(claims.toByteArray())
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(account.privateKey)
        signer.update(unsigned.toByteArray())
        return unsigned + "." + b64(signer.sign())
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
        const val ASSERTION_LIFETIME_SECONDS = 3600L
        val EARLY_REFRESH: Duration = Duration.ofSeconds(60)
        private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
