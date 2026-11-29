package com.cirava.app.data.location.cloud

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.contract.v1.CircleLocationsResponse
import com.cirava.contract.v1.CreateLocationGrantRequest
import com.cirava.contract.v1.LocationGrantDto
import com.cirava.contract.v1.LocationVisibilityResponse
import com.cirava.contract.v1.PublishLocationRequest
import com.cirava.contract.v1.PublishLocationResponse
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A snapshot read: the body when it changed, or `NotModified` when the version the phone holds is current. */
sealed interface SnapshotResult {
    data class Changed(val response: CircleLocationsResponse, val etag: String?) : SnapshotResult
    data object NotModified : SnapshotResult
}

/** The location calls of `/v1` (docs/adr/0038). A point is sent, never logged. */
interface RemoteLocationApi {
    suspend fun publish(access: Secret, request: PublishLocationRequest): ApiResult<PublishLocationResponse>
    suspend fun stopPublishing(access: Secret): ApiResult<Unit>
    suspend fun snapshot(access: Secret, circleId: String, etag: String?): ApiResult<SnapshotResult>
    suspend fun visibility(access: Secret): ApiResult<LocationVisibilityResponse>
    suspend fun grant(access: Secret, circleId: String, request: CreateLocationGrantRequest): ApiResult<LocationGrantDto>
    suspend fun revoke(access: Secret, grantId: String): ApiResult<LocationGrantDto>
    suspend fun deleteMyData(access: Secret): ApiResult<Unit>
    suspend fun realtimeMode(): ApiResult<String>
    /** [memberId]'s recent trail in [circleId], as far as the server lets this viewer read it (2026-11-29). */
    suspend fun history(access: Secret, circleId: String, memberId: String): ApiResult<com.cirava.contract.v1.MemberHistoryResponse> =
        ApiResult.Unreachable(UnsupportedOperationException("history"))
}

class KtorRemoteLocationApi(private val baseUrl: String, private val client: HttpClient = KtorIdentityApi.defaultClient()) : RemoteLocationApi {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private fun url(path: String) = baseUrl.trimEnd('/') + path
    private fun HttpRequestBuilder.bearer(token: Secret) = header(WireHeaders.AUTHORIZATION, "Bearer " + token.expose())
    private fun <T> HttpRequestBuilder.jsonBody(serializer: KSerializer<T>, body: T) { contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }
    private fun enc(id: String) = java.net.URLEncoder.encode(id, "UTF-8")

    private suspend fun <T> call(serializer: KSerializer<T>?, request: suspend () -> HttpResponse): ApiResult<T> {
        val response = try { request() } catch (e: CancellationException) { throw e } catch (e: Exception) { return ApiResult.Unreachable(e) }
        return try {
            @Suppress("UNCHECKED_CAST")
            if (response.status.isSuccess()) ApiResult.Ok(if (serializer == null) Unit as T else json.decodeFromString(serializer, response.bodyAsText())) else refusal(response)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { ApiResult.Unreachable(e) }
    }

    private suspend fun refusal(response: HttpResponse): ApiResult.Refused {
        val error = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject }.getOrNull()
        return ApiResult.Refused(
            status = response.status.value,
            code = error?.get("code")?.jsonPrimitive?.content ?: "InternalError",
            reason = error?.get("reason")?.jsonPrimitive?.content,
            message = error?.get("message")?.jsonPrimitive?.content ?: "The service answered unexpectedly.",
            retryAfterSeconds = response.headers[WireHeaders.RETRY_AFTER]?.toLongOrNull()
        )
    }

    override suspend fun publish(access: Secret, request: PublishLocationRequest) = call(PublishLocationResponse.serializer()) {
        client.post(url("/v1/location/publish")) { bearer(access); jsonBody(PublishLocationRequest.serializer(), request) }
    }

    override suspend fun stopPublishing(access: Secret) = call<Unit>(null) { client.delete(url("/v1/location/publish")) { bearer(access) } }

    override suspend fun snapshot(access: Secret, circleId: String, etag: String?): ApiResult<SnapshotResult> {
        val response = try {
            client.get(url("/v1/circles/${enc(circleId)}/locations")) { bearer(access); etag?.let { header("If-None-Match", it) } }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { return ApiResult.Unreachable(e) }
        return try {
            when {
                response.status == HttpStatusCode.NotModified -> ApiResult.Ok(SnapshotResult.NotModified)
                response.status.isSuccess() -> ApiResult.Ok(SnapshotResult.Changed(json.decodeFromString(CircleLocationsResponse.serializer(), response.bodyAsText()), response.headers["ETag"]))
                else -> refusal(response)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { ApiResult.Unreachable(e) }
    }

    override suspend fun visibility(access: Secret) = call(LocationVisibilityResponse.serializer()) { client.get(url("/v1/location/visibility")) { bearer(access) } }

    override suspend fun history(access: Secret, circleId: String, memberId: String) = call(com.cirava.contract.v1.MemberHistoryResponse.serializer()) {
        client.get(url("/v1/circles/${enc(circleId)}/members/${enc(memberId)}/history")) { bearer(access) }
    }

    override suspend fun grant(access: Secret, circleId: String, request: CreateLocationGrantRequest) = call(LocationGrantDto.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/location-grants")) { bearer(access); jsonBody(CreateLocationGrantRequest.serializer(), request) }
    }

    override suspend fun revoke(access: Secret, grantId: String) = call(LocationGrantDto.serializer()) { client.delete(url("/v1/location-grants/${enc(grantId)}")) { bearer(access) } }

    override suspend fun deleteMyData(access: Secret) = call<Unit>(null) { client.delete(url("/v1/location/history")) { bearer(access) } }

    override suspend fun realtimeMode(): ApiResult<String> {
        val response = try { client.get(url("/v1/meta")) } catch (e: CancellationException) { throw e } catch (e: Exception) { return ApiResult.Unreachable(e) }
        return try {
            if (!response.status.isSuccess()) refusal(response)
            else ApiResult.Ok(json.parseToJsonElement(response.bodyAsText()).jsonObject["realtime"]?.jsonPrimitive?.content ?: "poll")
        } catch (e: CancellationException) { throw e } catch (e: Exception) { ApiResult.Unreachable(e) }
    }
}
