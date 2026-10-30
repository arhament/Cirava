package com.cirava.app.data.privacy

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.PrivacySummaryResponse
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The person's data rights on the server (docs/adr/0051). */
interface PrivacyGateway {
    suspend fun summary(): PrivacyResult<PrivacySummaryResponse>

    /** Everything the server holds that is the person's, as the JSON document the server wrote. */
    suspend fun export(): PrivacyResult<String>

    /** The location trail and the latest point, gone from the server now. */
    suspend fun deleteLocationData(): PrivacyResult<Unit>
}

sealed interface PrivacyResult<out T> {
    data class Ok<T>(val value: T) : PrivacyResult<T>
    data class Refused(val message: String) : PrivacyResult<Nothing>
    data object Unreachable : PrivacyResult<Nothing>
}

/**
 * `/v1/account/privacy`, `/v1/account/export` and `/v1/location/history`. The export passes through as
 * text and is written only where the person chose; it is never logged or cached.
 */
class BackendPrivacyGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : PrivacyGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun summary() = call({ client.get(url("/v1/account/privacy")) { bearer(it) } }) { json.decodeFromString(PrivacySummaryResponse.serializer(), it) }

    override suspend fun export() = call({ client.get(url("/v1/account/export")) { bearer(it) } }) { it }

    override suspend fun deleteLocationData() = call({ client.delete(url("/v1/location/history")) { bearer(it) } }) { }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <T> call(request: suspend (Secret) -> HttpResponse, map: (String) -> T): PrivacyResult<T> {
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
                val message = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
                return@withAccess ApiResult.Ok(PrivacyResult.Refused(message?.takeIf { it.isNotBlank() } ?: "That couldn't be done. Try again."))
            }
            val mapped: PrivacyResult<T> = try {
                PrivacyResult.Ok(map(text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PrivacyResult.Refused("Cirava's answer could not be read. Try again.")
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: PrivacyResult.Unreachable
    }
}
