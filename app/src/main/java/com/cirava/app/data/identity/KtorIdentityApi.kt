package com.cirava.app.data.identity

import com.cirava.app.core.security.Secret
import com.cirava.contract.v1.AccountResponse
import com.cirava.contract.v1.AuditResponse
import com.cirava.contract.v1.DeleteAccountResponse
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.EmailCodeStartRequest
import com.cirava.contract.v1.EmailCodeStartResponse
import com.cirava.contract.v1.EmailCodeVerifyRequest
import com.cirava.contract.v1.PasskeyAuthenticationOptionsRequest
import com.cirava.contract.v1.PasskeyAuthenticationOptionsResponse
import com.cirava.contract.v1.PasskeyAuthenticationRequest
import com.cirava.contract.v1.PasskeyRegistrationOptionsResponse
import com.cirava.contract.v1.PasskeyRegistrationRequest
import com.cirava.contract.v1.PasskeyRegistrationResponse
import com.cirava.contract.v1.RefreshRequest
import com.cirava.contract.v1.RefreshResponse
import com.cirava.contract.v1.RevokeAllRequest
import com.cirava.contract.v1.RevokeAllResponse
import com.cirava.contract.v1.SessionsResponse
import com.cirava.contract.v1.SignInResponse
import com.cirava.contract.v1.WireHeaders
import com.cirava.contract.v1.PasskeyRenameRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import java.io.IOException

/**
 * The `/v1` identity contract over HTTP. Bodies are the shared DTOs, encoded with
 * strict JSON on both sides. Every failure maps to [ApiResult]: the envelope when
 * the server answered, [ApiResult.Unreachable] when it did not — the transport never
 * decides anything about the session. Nothing is logged here: a request line would
 * carry a token or an address.
 */
class KtorIdentityApi(
    private val baseUrl: String,
    private val client: HttpClient = defaultClient()
) : IdentityApi {

    private val json = Json { ignoreUnknownKeys = false; explicitNulls = false; encodeDefaults = true }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(token: Secret) = header(WireHeaders.AUTHORIZATION, "Bearer " + token.expose())

    private fun <T> HttpRequestBuilder.jsonBody(serializer: KSerializer<T>, body: T) {
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(serializer, body))
    }

    private suspend fun <T> call(serializer: KSerializer<T>?, request: suspend () -> HttpResponse): ApiResult<T> {
        val response = try {
            request()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return ApiResult.Unreachable(e)
        } catch (e: Exception) {
            return ApiResult.Unreachable(e)
        }
        return try {
            if (response.status.isSuccess()) {
                @Suppress("UNCHECKED_CAST")
                if (serializer == null) ApiResult.Ok(Unit as T) else ApiResult.Ok(json.decodeFromString(serializer, response.bodyAsText()))
            } else {
                refusal(response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Unreachable(e)
        }
    }

    private suspend fun refusal(response: HttpResponse): ApiResult.Refused {
        val text = response.bodyAsText()
        val error = runCatching { json.parseToJsonElement(text).jsonObject["error"]!!.jsonObject }.getOrNull()
        return ApiResult.Refused(
            status = response.status.value,
            code = error?.get("code")?.jsonPrimitive?.content ?: statusCode(response.status),
            reason = error?.get("reason")?.jsonPrimitive?.content,
            message = error?.get("message")?.jsonPrimitive?.content ?: "The service answered unexpectedly.",
            retryAfterSeconds = response.headers[WireHeaders.RETRY_AFTER]?.toLongOrNull()
        )
    }

    private fun statusCode(status: HttpStatusCode) = when (status.value) {
        401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "NotFound"; 409 -> "Conflict"; 429 -> "RateLimited"; 503 -> "Unavailable"
        else -> "InternalError"
    }

    override suspend fun startEmail(email: String, device: DeviceDescriptor) = call(EmailCodeStartResponse.serializer()) {
        client.post(url("/v1/auth/email/start")) { jsonBody(EmailCodeStartRequest.serializer(), EmailCodeStartRequest(email, device)) }
    }

    override suspend fun verifyEmail(challengeId: String, code: String, device: DeviceDescriptor, deviceKey: String?) = call(SignInResponse.serializer()) {
        client.post(url("/v1/auth/email/verify")) {
            deviceKey?.let { header(WireHeaders.DEVICE_KEY, it) }
            jsonBody(EmailCodeVerifyRequest.serializer(), EmailCodeVerifyRequest(challengeId, code, device))
        }
    }

    override suspend fun refresh(refreshToken: Secret, deviceId: String, proof: RefreshProof?) = call(RefreshResponse.serializer()) {
        client.post(url("/v1/auth/refresh")) {
            proof?.let { header(WireHeaders.DEVICE_KEY, it.publicKey); header(WireHeaders.REFRESH_PROOF, it.signature) }
            jsonBody(RefreshRequest.serializer(), RefreshRequest(refreshToken.expose(), deviceId))
        }
    }

    override suspend fun logout(accessToken: Secret) = call<Unit>(null) { client.post(url("/v1/auth/logout")) { bearer(accessToken) } }

    override suspend fun account(accessToken: Secret) = call(AccountResponse.serializer()) { client.get(url("/v1/account")) { bearer(accessToken) } }

    override suspend fun sessions(accessToken: Secret) = call(SessionsResponse.serializer()) { client.get(url("/v1/sessions")) { bearer(accessToken) } }

    override suspend fun revokeSession(accessToken: Secret, sessionId: String) = call<Unit>(null) {
        client.delete(url("/v1/sessions/" + java.net.URLEncoder.encode(sessionId, "UTF-8"))) { bearer(accessToken) }
    }

    override suspend fun revokeAllSessions(accessToken: Secret, keepCurrent: Boolean) = call(RevokeAllResponse.serializer()) {
        client.post(url("/v1/sessions/revoke-all")) { bearer(accessToken); jsonBody(RevokeAllRequest.serializer(), RevokeAllRequest(keepCurrent)) }
    }

    override suspend fun deleteAccount(accessToken: Secret) = call(DeleteAccountResponse.serializer()) { client.delete(url("/v1/account")) { bearer(accessToken) } }

    override suspend fun audit(accessToken: Secret) = call(AuditResponse.serializer()) { client.get(url("/v1/account/audit")) { bearer(accessToken) } }

    override suspend fun passkeyRegistrationOptions(accessToken: Secret) = call(PasskeyRegistrationOptionsResponse.serializer()) {
        client.post(url("/v1/auth/passkeys/register/options")) { bearer(accessToken) }
    }

    override suspend fun registerPasskey(accessToken: Secret, challengeId: String, credentialJson: String, name: String) = call(PasskeyRegistrationResponse.serializer()) {
        client.post(url("/v1/auth/passkeys/register")) { bearer(accessToken); jsonBody(PasskeyRegistrationRequest.serializer(), PasskeyRegistrationRequest(challengeId, credentialJson, name)) }
    }

    override suspend fun passkeyAuthenticationOptions(device: DeviceDescriptor) = call(PasskeyAuthenticationOptionsResponse.serializer()) {
        client.post(url("/v1/auth/passkeys/authenticate/options")) { jsonBody(PasskeyAuthenticationOptionsRequest.serializer(), PasskeyAuthenticationOptionsRequest(device)) }
    }

    override suspend fun authenticatePasskey(challengeId: String, credentialJson: String, device: DeviceDescriptor, deviceKey: String?) = call(SignInResponse.serializer()) {
        client.post(url("/v1/auth/passkeys/authenticate")) { deviceKey?.let { header(WireHeaders.DEVICE_KEY, it) }; jsonBody(PasskeyAuthenticationRequest.serializer(), PasskeyAuthenticationRequest(challengeId, credentialJson, device)) }
    }

    override suspend fun renamePasskey(accessToken: Secret, credentialId: String, name: String) = call<Unit>(null) {
        client.put(url("/v1/passkeys/" + java.net.URLEncoder.encode(credentialId, "UTF-8"))) { bearer(accessToken); jsonBody(PasskeyRenameRequest.serializer(), PasskeyRenameRequest(name)) }
    }

    override suspend fun removePasskey(accessToken: Secret, credentialId: String) = call<Unit>(null) {
        client.delete(url("/v1/passkeys/" + java.net.URLEncoder.encode(credentialId, "UTF-8"))) { bearer(accessToken) }
    }

    override suspend fun removeAllPasskeys(accessToken: Secret) = call(com.cirava.contract.v1.PasskeyRevokeAllResponse.serializer()) {
        client.post(url("/v1/passkeys/revoke-all")) { bearer(accessToken) }
    }

    /** No bearer: the sign-in screen needs this before there is a session, and every field is public. */
    override suspend fun passkeyConfiguration() = call(com.cirava.contract.v1.PasskeyConfigurationResponse.serializer()) {
        client.get(url("/v1/auth/passkeys/configuration"))
    }

    companion object {
        /** OkHttp under Ktor: bounded timeouts, no logging plugin, no retries that could double a mutation. */
        fun defaultClient(): HttpClient = HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) { connectTimeoutMillis = 10_000; requestTimeoutMillis = 20_000; socketTimeoutMillis = 20_000 }
        }
    }
}
