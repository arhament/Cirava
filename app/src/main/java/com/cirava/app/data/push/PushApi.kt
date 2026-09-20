package com.cirava.app.data.push

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.contract.v1.PushPlatforms
import com.cirava.contract.v1.PushTokenRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The two push calls of `/v1` (docs/adr/0036). The token is sent, never logged, never read back. */
interface PushApi {
    suspend fun register(access: Secret, token: String): ApiResult<Unit>
    suspend fun unregister(access: Secret): ApiResult<Unit>
}

class KtorPushApi(private val baseUrl: String, private val client: HttpClient = KtorIdentityApi.defaultClient()) : PushApi {
    private val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true }

    override suspend fun register(access: Secret, token: String): ApiResult<Unit> = call {
        client.put("$baseUrl/v1/push/token") {
            header(HttpHeaders.Authorization, "Bearer ${access.expose()}")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PushTokenRequest.serializer(), PushTokenRequest(PushPlatforms.FCM, token)))
        }
    }

    override suspend fun unregister(access: Secret): ApiResult<Unit> = call {
        client.delete("$baseUrl/v1/push/token") { header(HttpHeaders.Authorization, "Bearer ${access.expose()}") }
    }

    private suspend fun call(request: suspend () -> HttpResponse): ApiResult<Unit> {
        val response = try { request() } catch (e: CancellationException) { throw e } catch (e: Exception) { return ApiResult.Unreachable(e) }
        if (response.status.value in 200..299) return ApiResult.Ok(Unit)
        val body = runCatching { response.bodyAsText() }.getOrDefault("")
        val error = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonObject }.getOrNull()
        return ApiResult.Refused(
            status = response.status.value,
            code = error?.get("code")?.jsonPrimitive?.content ?: "Unknown",
            reason = error?.get("reason")?.jsonPrimitive?.content,
            message = error?.get("message")?.jsonPrimitive?.content ?: "The server refused the request.",
            retryAfterSeconds = null
        )
    }
}
