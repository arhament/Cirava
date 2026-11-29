package com.cirava.app.data.trust

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.ReportReceipt
import com.cirava.contract.v1.SubmitReportRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What happened to a report (2026-11-29). */
sealed interface ReportResult {
    /** Received; [alreadyReceived] when this person had already reported the same open thing. */
    data class Sent(val alreadyReceived: Boolean) : ReportResult
    /** The server said no, with its own words (invalid, or no longer available to report). */
    data class Refused(val message: String) : ReportResult
    /** No answer: offline or the server unreachable. Nothing was stored; the same report can be sent again. */
    data object Unreachable : ReportResult
    /** This build has no server. */
    data object NoServer : ReportResult
}

/** `POST /v1/reports`. */
interface ReportGateway {
    suspend fun submit(request: SubmitReportRequest): ReportResult

    object None : ReportGateway {
        override suspend fun submit(request: SubmitReportRequest) = ReportResult.NoServer
    }
}

class BackendReportGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : ReportGateway {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun submit(request: SubmitReportRequest): ReportResult {
        val outcome = session.withAccess { access: Secret ->
            val response = try {
                client.post(baseUrl.trimEnd('/') + "/v1/reports") {
                    header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(SubmitReportRequest.serializer(), request))
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            if (response.status.isSuccess()) {
                val receipt = runCatching { json.decodeFromString(ReportReceipt.serializer(), text) }.getOrNull()
                ApiResult.Ok(ReportResult.Sent(receipt?.alreadyReceived == true))
            } else {
                val message = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
                ApiResult.Ok(ReportResult.Refused(message?.takeIf { it.isNotBlank() } ?: "That couldn't be reported. Try again."))
            }
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: ReportResult.Unreachable
    }
}
