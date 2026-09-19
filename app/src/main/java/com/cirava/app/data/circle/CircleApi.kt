package com.cirava.app.data.circle

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.contract.v1.ChangeRoleRequest
import com.cirava.contract.v1.CircleMutationResponse
import com.cirava.contract.v1.CirclesSnapshot
import com.cirava.contract.v1.CreateCircleRequest
import com.cirava.contract.v1.CreateInvitationRequest
import com.cirava.contract.v1.CreateInvitationResponse
import com.cirava.contract.v1.InvitationTokenRequest
import com.cirava.contract.v1.RenameCircleRequest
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
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The circle contract as the app calls it (docs/adr/0034). Each mutation carries the
 * idempotency key the caller minted for that attempt, so a retry after a lost answer
 * replays instead of repeating.
 */
interface CircleApi {
    suspend fun snapshot(access: Secret): ApiResult<CirclesSnapshot>
    suspend fun create(access: Secret, key: String, request: CreateCircleRequest): ApiResult<CircleMutationResponse>
    suspend fun rename(access: Secret, key: String, circleId: String, request: RenameCircleRequest): ApiResult<CircleMutationResponse>
    suspend fun dissolve(access: Secret, key: String, circleId: String): ApiResult<CircleMutationResponse>
    suspend fun leave(access: Secret, key: String, circleId: String): ApiResult<CircleMutationResponse>
    suspend fun confirm(access: Secret, key: String, circleId: String, accountId: String): ApiResult<CircleMutationResponse>
    suspend fun remove(access: Secret, key: String, circleId: String, accountId: String): ApiResult<CircleMutationResponse>
    suspend fun changeRole(access: Secret, key: String, circleId: String, accountId: String, request: ChangeRoleRequest): ApiResult<CircleMutationResponse>
    suspend fun transferOwnership(access: Secret, key: String, circleId: String, accountId: String): ApiResult<CircleMutationResponse>
    suspend fun invite(access: Secret, key: String, circleId: String, request: CreateInvitationRequest): ApiResult<CreateInvitationResponse>
    suspend fun accept(access: Secret, key: String, request: InvitationTokenRequest): ApiResult<CircleMutationResponse>
    suspend fun revoke(access: Secret, invitationId: String): ApiResult<CircleMutationResponse>
}

class KtorCircleApi(private val baseUrl: String, private val client: HttpClient = KtorIdentityApi.defaultClient()) : CircleApi {

    private val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true }

    private fun url(path: String) = baseUrl.trimEnd('/') + path
    private fun HttpRequestBuilder.bearer(token: Secret) = header(WireHeaders.AUTHORIZATION, "Bearer " + token.expose())
    private fun HttpRequestBuilder.idempotent(key: String) = header(WireHeaders.IDEMPOTENCY_KEY, key)
    private fun <T> HttpRequestBuilder.jsonBody(serializer: KSerializer<T>?, body: T?) {
        contentType(ContentType.Application.Json)
        setBody(if (serializer != null && body != null) json.encodeToString(serializer, body) else "{}")
    }

    private suspend fun <T> call(serializer: KSerializer<T>, request: suspend () -> HttpResponse): ApiResult<T> {
        val response = try {
            request()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ApiResult.Unreachable(e)
        }
        return try {
            if (response.status.isSuccess()) ApiResult.Ok(json.decodeFromString(serializer, response.bodyAsText())) else refusal(response)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Unreachable(e)
        }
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

    private fun enc(id: String) = java.net.URLEncoder.encode(id, "UTF-8")

    override suspend fun snapshot(access: Secret) = call(CirclesSnapshot.serializer()) { client.get(url("/v1/circles")) { bearer(access) } }

    override suspend fun create(access: Secret, key: String, request: CreateCircleRequest) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles")) { bearer(access); idempotent(key); jsonBody(CreateCircleRequest.serializer(), request) }
    }

    override suspend fun rename(access: Secret, key: String, circleId: String, request: RenameCircleRequest) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/rename")) { bearer(access); idempotent(key); jsonBody(RenameCircleRequest.serializer(), request) }
    }

    override suspend fun dissolve(access: Secret, key: String, circleId: String) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/dissolve")) { bearer(access); idempotent(key); jsonBody<Unit>(null, null) }
    }

    override suspend fun leave(access: Secret, key: String, circleId: String) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/leave")) { bearer(access); idempotent(key); jsonBody<Unit>(null, null) }
    }

    override suspend fun confirm(access: Secret, key: String, circleId: String, accountId: String) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/members/${enc(accountId)}/confirm")) { bearer(access); idempotent(key); jsonBody<Unit>(null, null) }
    }

    override suspend fun remove(access: Secret, key: String, circleId: String, accountId: String) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/members/${enc(accountId)}/remove")) { bearer(access); idempotent(key); jsonBody<Unit>(null, null) }
    }

    override suspend fun changeRole(access: Secret, key: String, circleId: String, accountId: String, request: ChangeRoleRequest) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/members/${enc(accountId)}/role")) { bearer(access); idempotent(key); jsonBody(ChangeRoleRequest.serializer(), request) }
    }

    override suspend fun transferOwnership(access: Secret, key: String, circleId: String, accountId: String) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/members/${enc(accountId)}/transfer-ownership")) { bearer(access); idempotent(key); jsonBody<Unit>(null, null) }
    }

    override suspend fun invite(access: Secret, key: String, circleId: String, request: CreateInvitationRequest) = call(CreateInvitationResponse.serializer()) {
        client.post(url("/v1/circles/${enc(circleId)}/invitations")) { bearer(access); idempotent(key); jsonBody(CreateInvitationRequest.serializer(), request) }
    }

    override suspend fun accept(access: Secret, key: String, request: InvitationTokenRequest) = call(CircleMutationResponse.serializer()) {
        client.post(url("/v1/invitations/accept")) { bearer(access); idempotent(key); jsonBody(InvitationTokenRequest.serializer(), request) }
    }

    override suspend fun revoke(access: Secret, invitationId: String) = call(CircleMutationResponse.serializer()) {
        client.delete(url("/v1/invitations/${enc(invitationId)}")) { bearer(access) }
    }
}
