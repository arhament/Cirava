package com.cirava.backend.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.content.TextContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/**
 * The FCM sender against a scripted Google (docs/adr/0036): a correctly signed
 * service-account assertion, one bearer token reused until it nears expiry, a
 * data-only message carrying exactly the wake-up, and every platform answer mapped to
 * the result the fan-out acts on.
 */
class FcmPushSenderTest {
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded) + "\n-----END PRIVATE KEY-----\n"
    private val serviceAccountJson = Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), kotlinx.serialization.json.buildJsonObject {
        put("type", kotlinx.serialization.json.JsonPrimitive("service_account"))
        put("project_id", kotlinx.serialization.json.JsonPrimitive("cirava-test"))
        put("private_key", kotlinx.serialization.json.JsonPrimitive(pem))
        put("client_email", kotlinx.serialization.json.JsonPrimitive("fcm@cirava-test.iam.gserviceaccount.com"))
        put("token_uri", kotlinx.serialization.json.JsonPrimitive("https://oauth2.googleapis.com/token"))
    })
    private val account = GoogleServiceAccount.parse(serviceAccountJson)
    private var now = Instant.parse("2026-09-19T12:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }
    private val wakeUp = PushWakeUp("6f1a0a2e-0000-4000-8000-000000000001", "circle", "7b2b0b3f-0000-4000-8000-000000000002")

    private class Google(var fcmAnswer: (HttpRequestData) -> Pair<HttpStatusCode, String> = { HttpStatusCode.OK to """{"name":"projects/cirava-test/messages/1"}""" }) {
        val tokenRequests = mutableListOf<String>()
        val fcmRequests = mutableListOf<Pair<Map<String, String>, String>>()
        val engine = MockEngine { request ->
            when (request.url.host) {
                "oauth2.googleapis.com" -> {
                    tokenRequests += request.body.text()
                    respond("""{"access_token":"ya29.token-${tokenRequests.size}","expires_in":3600,"token_type":"Bearer"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                }
                "fcm.googleapis.com" -> {
                    fcmRequests += request.headers.entries().associate { it.key to it.value.joinToString() } to request.body.text()
                    val (status, body) = fcmAnswer(request)
                    respond(body, status, headersOf("Content-Type", "application/json"))
                }
                else -> error("unexpected host ${request.url.host}")
            }
        }
        val client = HttpClient(engine) { expectSuccess = false }
    }

    private fun sender(google: Google) = FcmPushSender(account, google.client, clock)

    @Test
    fun `the assertion is a valid RS256 JWT for the messaging scope and the account`() {
        val jwt = sender(Google()).signedJwt(now)
        val (header, claims, signature) = jwt.split(".")
        fun decode(s: String) = String(Base64.getUrlDecoder().decode(s))
        assertEquals("""{"alg":"RS256","typ":"JWT"}""", decode(header))
        val c = Json.parseToJsonElement(decode(claims)).jsonObject
        assertEquals("fcm@cirava-test.iam.gserviceaccount.com", c["iss"]!!.jsonPrimitive.content)
        assertEquals(FcmPushSender.SCOPE, c["scope"]!!.jsonPrimitive.content)
        assertEquals("https://oauth2.googleapis.com/token", c["aud"]!!.jsonPrimitive.content)
        assertEquals(now.epochSecond, c["iat"]!!.jsonPrimitive.content.toLong())
        assertEquals(now.epochSecond + 3600, c["exp"]!!.jsonPrimitive.content.toLong())
        val verifier = Signature.getInstance("SHA256withRSA").apply { initVerify(keys.public); update("$header.$claims".toByteArray()) }
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(signature)), "signed by the service account's key")
    }

    @Test
    fun `a message is data-only, high priority, carries exactly the wake-up, and reuses the bearer token`() = runBlocking {
        val google = Google()
        val s = sender(google)
        assertEquals(PushSendResult.Sent, s.send("tok-1", wakeUp))
        assertEquals(PushSendResult.Sent, s.send("tok-2", wakeUp))
        assertEquals(1, google.tokenRequests.size, "one grant for both sends")
        assertTrue(google.tokenRequests.single().startsWith("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion="))
        val (headers, body) = google.fcmRequests.first()
        assertEquals("Bearer ya29.token-1", headers["Authorization"])
        val message = Json.parseToJsonElement(body).jsonObject["message"]!!.jsonObject
        assertEquals(setOf("token", "data", "android"), message.keys, "no notification block: the phone decides what to show after fetching the fact")
        assertEquals("tok-1", message["token"]!!.jsonPrimitive.content)
        assertEquals(mapOf("eventId" to wakeUp.eventId, "targetType" to "circle", "targetId" to wakeUp.targetId), message["data"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertEquals("high", message["android"]!!.jsonObject["priority"]!!.jsonPrimitive.content)
        assertEquals("86400s", message["android"]!!.jsonObject["ttl"]!!.jsonPrimitive.content)

        // Near expiry the token is refreshed before use.
        now = now.plusSeconds(3600 - 30)
        assertEquals(PushSendResult.Sent, s.send("tok-3", wakeUp))
        assertEquals(2, google.tokenRequests.size)
        assertEquals("Bearer ya29.token-2", google.fcmRequests.last().first["Authorization"])
    }

    @Test
    fun `a phone that was off overnight still hears about safety, never about a call that stopped ringing`() = runBlocking {
        val google = Google()
        val s = sender(google)
        suspend fun android(target: String, urgent: Boolean = true): Pair<String, String> {
            s.send("tok", com.cirava.backend.push.PushWakeUp("e", target, "t", urgent))
            val a = Json.parseToJsonElement(google.fcmRequests.last().second).jsonObject["message"]!!.jsonObject["android"]!!.jsonObject
            return a["priority"]!!.jsonPrimitive.content to a["ttl"]!!.jsonPrimitive.content
        }
        assertEquals("high" to "86400s", android(com.cirava.contract.v1.PushKeys.TARGET_SAFETY))
        assertEquals("high" to "86400s", android(com.cirava.contract.v1.PushKeys.TARGET_CONTACT_ALERT))
        assertEquals("high" to "86400s", android(com.cirava.contract.v1.PushKeys.TARGET_CONVERSATION))
        assertEquals("high" to "60s", android(com.cirava.contract.v1.PushKeys.TARGET_CALL))
        assertEquals("high" to "3600s", android(com.cirava.contract.v1.PushKeys.TARGET_GATHERING_SOON))
        // Somebody's own act echoed to their own phone must not spend the priority a help request needs.
        assertEquals("normal" to "86400s", android(com.cirava.contract.v1.PushKeys.TARGET_CIRCLE, urgent = false))
        assertTrue(google.fcmRequests.none { "urgent" in it.second }, "how urgent it is stays on the server")
    }

    @Test
    fun `platform answers map onto dead, unavailable and sent`() = runBlocking {
        val google = Google()
        val s = sender(google)
        google.fcmAnswer = { HttpStatusCode.NotFound to """{"error":{"code":404,"status":"NOT_FOUND","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}""" }
        assertEquals(PushSendResult.DeadToken("UNREGISTERED"), s.send("tok-dead", wakeUp))
        google.fcmAnswer = { HttpStatusCode.BadRequest to """{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"INVALID_ARGUMENT"},{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.token","description":"Invalid registration token"}]}]}}""" }
        assertEquals(PushSendResult.DeadToken("INVALID_ARGUMENT"), s.send("tok-bad", wakeUp))
        google.fcmAnswer = { HttpStatusCode.BadRequest to """{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"INVALID_ARGUMENT"},{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.android.ttl","description":"Invalid duration"}]}]}}""" }
        assertEquals(PushSendResult.Unavailable("INVALID_ARGUMENT"), s.send("tok-1", wakeUp), "a fault in our message is not a dead token")
        google.fcmAnswer = { HttpStatusCode.Forbidden to """{"error":{"code":403,"status":"PERMISSION_DENIED","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"SENDER_ID_MISMATCH"}]}}""" }
        assertEquals(PushSendResult.DeadToken("SENDER_ID_MISMATCH"), s.send("tok-other-project", wakeUp))
        google.fcmAnswer = { HttpStatusCode.Forbidden to """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"The caller does not have permission"}}""" }
        assertEquals(PushSendResult.Unavailable("PERMISSION_DENIED"), s.send("tok-1", wakeUp), "our own permissions are never the token's fault")
        google.fcmAnswer = { HttpStatusCode.BadRequest to """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Invalid JSON payload received."}}""" }
        assertEquals(PushSendResult.Unavailable("INVALID_ARGUMENT"), s.send("tok-1", wakeUp), "a malformed message of ours is not a dead token")
        google.fcmAnswer = { HttpStatusCode.TooManyRequests to """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"QUOTA_EXCEEDED"}]}}""" }
        assertEquals(PushSendResult.Unavailable("QUOTA_EXCEEDED"), s.send("tok-1", wakeUp))
        google.fcmAnswer = { HttpStatusCode.ServiceUnavailable to "" }
        assertEquals(PushSendResult.Unavailable("503"), s.send("tok-1", wakeUp))
        // A rejected bearer token is dropped so the next send grants again.
        google.fcmAnswer = { HttpStatusCode.Unauthorized to """{"error":{"code":401,"status":"UNAUTHENTICATED"}}""" }
        assertEquals(PushSendResult.Unavailable("UNAUTHENTICATED"), s.send("tok-1", wakeUp))
        google.fcmAnswer = { HttpStatusCode.OK to "{}" }
        assertEquals(PushSendResult.Sent, s.send("tok-1", wakeUp))
        assertEquals(2, google.tokenRequests.size)
    }

    @Test
    fun `a broken service account is refused at parse time and never logged`() {
        assertThrows<IllegalArgumentException> { GoogleServiceAccount.parse("not json") }
        assertThrows<IllegalArgumentException> { GoogleServiceAccount.parse("""{"type":"user"}""") }
        assertThrows<IllegalArgumentException> { GoogleServiceAccount.parse(serviceAccountJson.replace("private_key", "private_keys")) }
        assertThrows<IllegalArgumentException> { GoogleServiceAccount.parse(serviceAccountJson.replace("MII", "!!!")) }
        val text = account.toString()
        assertTrue(!text.contains("PRIVATE") && text.contains("cirava-test"), text)
    }

    companion object {
        private fun OutgoingContent.text(): String = when (this) {
            is TextContent -> text
            is OutgoingContent.ByteArrayContent -> String(bytes())
            else -> error("unexpected body ${this::class}")
        }
    }
}
