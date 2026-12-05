package com.cirava.backend.testing

import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.EmailCodeVerifyRequest
import com.cirava.contract.v1.SessionGrant
import com.cirava.contract.v1.SignInResponse
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals

/** The steps every identity test repeats, over the real HTTP contract. */
object IdentityClient {
    val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true }

    fun device(id: String = "device-test-0001", name: String = "Test phone") = DeviceDescriptor(id, name, "android", "1.0-test")

    suspend inline fun <reified T> HttpResponse.parse(serializer: KSerializer<T>): T = json.decodeFromString(serializer, bodyAsText())

    suspend fun HttpResponse.errorCode(): String = json.parseToJsonElement(bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
    suspend fun HttpResponse.errorReason(): String? = json.parseToJsonElement(bodyAsText()).jsonObject["error"]!!.jsonObject["reason"]?.jsonPrimitive?.content

    suspend fun startEmail(client: HttpClient, email: String, device: DeviceDescriptor = device()): EmailCodeStartResponse {
        val r = client.post("/v1/auth/email/start") { contentType(ContentType.Application.Json); setBody(json.encodeToString(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(email, device))) }
        assertEquals(HttpStatusCode.Accepted, r.status, r.bodyAsText())
        return r.parse(EmailCodeStartResponse.serializer())
    }

    /** The code the local sink holds for the address: what a person would read in their inbox. */
    fun lastCode(sink: LocalSinkEmailProvider, email: String): String {
        val text = sink.messagesFor(email.trim().lowercase()).last().text
        return Regex("code is (\\d{6})").find(text)!!.groupValues[1]
    }

    /** [deviceKey] is sent as the app sends it: the install's public key, binding the session to it. */
    suspend fun verifyEmail(client: HttpClient, challengeId: String, code: String, device: DeviceDescriptor = device(), deviceKey: String? = null): HttpResponse =
        client.post("/v1/auth/email/verify") { contentType(ContentType.Application.Json); deviceKey?.let { header(WireHeaders.DEVICE_KEY, it) }; setBody(json.encodeToString(EmailCodeVerifyRequest.serializer(), EmailCodeVerifyRequest(challengeId, code, device))) }

    /** Full sign-in: start, read the code from the sink, verify. */
    suspend fun signIn(client: HttpClient, sink: LocalSinkEmailProvider, email: String, device: DeviceDescriptor = device(), deviceKey: String? = null): SignInResponse {
        val started = startEmail(client, email, device)
        val r = verifyEmail(client, started.challengeId, lastCode(sink, email), device, deviceKey)
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return r.parse(SignInResponse.serializer())
    }

    fun bearer(grant: SessionGrant): String = "Bearer ${grant.accessToken}"

    fun io.ktor.client.request.HttpRequestBuilder.auth(grant: SessionGrant) = header("Authorization", bearer(grant))
}
