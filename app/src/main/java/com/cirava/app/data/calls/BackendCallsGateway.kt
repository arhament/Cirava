package com.cirava.app.data.calls

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.calls.CallResult
import com.cirava.app.domain.calls.CallsGateway
import com.cirava.app.domain.calls.IceConfig
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.AnswerCallRequest
import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.CallResponse
import com.cirava.contract.v1.CallsResponse
import com.cirava.contract.v1.EndCallRequest
import com.cirava.contract.v1.IceServersResponse
import com.cirava.contract.v1.StartCallRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `/v1/calls` (docs/adr/0050). Session descriptions travel in these bodies and nowhere else — never
 * into a log line or an exception message: they carry this phone's network addresses.
 */
class BackendCallsGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : CallsGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun iceServers() =
        call(IceServersResponse.serializer(), { client.get(url("/v1/calls/ice-servers")) { bearer(it) } }) { IceConfig(it.servers, it.relayAvailable) }

    override suspend fun start(callId: String, conversationId: String, media: String, offerSdp: String) =
        post("/v1/calls", StartCallRequest.serializer(), StartCallRequest(callId, conversationId, media, offerSdp))

    override suspend fun get(callId: String) =
        call(CallResponse.serializer(), { client.get(url("/v1/calls/$callId")) { bearer(it) } }) { it.call }

    override suspend fun answer(callId: String, answerSdp: String) =
        post("/v1/calls/$callId/answer", AnswerCallRequest.serializer(), AnswerCallRequest(answerSdp))

    override suspend fun end(callId: String, reason: String) =
        post("/v1/calls/$callId/end", EndCallRequest.serializer(), EndCallRequest(reason))

    override suspend fun heartbeat(callId: String) =
        call(CallResponse.serializer(), { access -> client.post(url("/v1/calls/$callId/heartbeat")) { bearer(access) } }) { it.call }

    override suspend fun history(): CallResult<List<CallDto>> =
        call(CallsResponse.serializer(), { client.get(url("/v1/calls")) { bearer(it) } }) { it.calls }

    private suspend fun <B> post(path: String, serializer: KSerializer<B>, body: B): CallResult<CallDto> =
        call(CallResponse.serializer(), { access ->
            client.post(url(path)) { bearer(access); contentType(ContentType.Application.Json); setBody(json.encodeToString(serializer, body)) }
        }) { it.call }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <B, T> call(serializer: KSerializer<B>, request: suspend (Secret) -> HttpResponse, map: (B) -> T): CallResult<T> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            if (!response.status.isSuccess()) {
                val error = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonObject }.getOrNull()
                val message = error?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "That couldn't be done. Try again."
                return@withAccess ApiResult.Ok(CallResult.Refused(message, error?.get("reason")?.jsonPrimitive?.contentOrNull))
            }
            val mapped: CallResult<T> = try {
                CallResult.Ok(map(json.decodeFromString(serializer, text)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallResult.Refused("Cirava's answer could not be read. Try again.")
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: CallResult.Unreachable
    }
}
