package com.cirava.app.data.assistant

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.assistant.AssistantAvailability
import com.cirava.app.domain.assistant.AssistantGateway
import com.cirava.app.domain.assistant.AssistantResult
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.AskAssistantRequest
import com.cirava.contract.v1.AskAssistantResponse
import com.cirava.contract.v1.AssistantMessageDto
import com.cirava.contract.v1.AssistantStatusResponse
import com.cirava.contract.v1.TaskDto
import com.cirava.contract.v1.TaskResponse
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
import java.time.ZoneId

/**
 * `/v1/assistant` (docs/adr/0049). The question, the labels and the answer travel in these bodies and
 * nowhere else — never into a log line or an exception message.
 */
class BackendAssistantGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : AssistantGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun status(): AssistantResult<AssistantAvailability> =
        call(AssistantStatusResponse.serializer(), { client.get(url("/v1/assistant/status")) { bearer(it) } }) {
            if (it.available) AssistantAvailability.Available(it.model) else AssistantAvailability.NotSetUp
        }

    override suspend fun ask(circleId: CircleId, messages: List<AssistantMessageDto>, labels: Map<AccountId, String>, zone: ZoneId) =
        call(AskAssistantResponse.serializer(), { access ->
            client.post(url("/v1/assistant/ask")) {
                bearer(access); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(
                    AskAssistantRequest.serializer(),
                    AskAssistantRequest(circleId.value, messages, labels.mapKeys { it.key.value }, zone.id)
                ))
            }
        }) { it }

    override suspend fun confirm(proposalId: String): AssistantResult<TaskDto> =
        call(TaskResponse.serializer(), { access ->
            client.post(url("/v1/assistant/proposals/$proposalId/confirm")) { bearer(access); contentType(ContentType.Application.Json); setBody("{}") }
        }) { it.task }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <B, T> call(serializer: KSerializer<B>, request: suspend (Secret) -> HttpResponse, map: (B) -> T): AssistantResult<T> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(refusal(text))
            val mapped: AssistantResult<T> = try {
                AssistantResult.Ok(map(json.decodeFromString(serializer, text)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AssistantResult.Refused("Cirava's answer could not be read. Try again.")
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: AssistantResult.Unreachable
    }

    /** The server's own message — written for people, free of internal detail — and its reason. */
    private fun refusal(body: String): AssistantResult.Refused {
        val error = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonObject }.getOrNull()
        val message = error?.get("message")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "That couldn't be done. Try again."
        return AssistantResult.Refused(message, error?.get("reason")?.jsonPrimitive?.contentOrNull)
    }
}
