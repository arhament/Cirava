package com.cirava.app.data.trust

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.AcceptTermsRequest
import com.cirava.contract.v1.TermsStatusResponse
import com.cirava.contract.v1.TermsVersions
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

sealed interface TermsOutcome {
    data class Accepted(val status: TermsStatusResponse) : TermsOutcome
    /** The server holds newer terms than this app shows: the app needs updating before it can accept. */
    data object Outdated : TermsOutcome
    data object Refused : TermsOutcome
    /** Nothing was recorded: offline or the server unreachable. */
    data object Unreachable : TermsOutcome
    data object NoServer : TermsOutcome
}

/** `/v1/account/terms` (2026-11-29). */
interface TermsGateway {
    suspend fun status(): TermsStatusResponse?
    suspend fun accept(version: String): TermsOutcome

    object None : TermsGateway {
        override suspend fun status(): TermsStatusResponse? = null
        override suspend fun accept(version: String) = TermsOutcome.NoServer
    }
}

class BackendTermsGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : TermsGateway {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private fun url(path: String) = baseUrl.trimEnd('/') + path
    private fun HttpRequestBuilder.bearer(access: Secret) = header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())

    override suspend fun status(): TermsStatusResponse? {
        val outcome = session.withAccess { access ->
            val response = try { client.get(url("/v1/account/terms")) { bearer(access) } } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            ApiResult.Ok(if (response.status.isSuccess()) runCatching { json.decodeFromString(TermsStatusResponse.serializer(), text) }.getOrNull() else null)
        }
        return (outcome as? AccountOutcome.Ok)?.value
    }

    override suspend fun accept(version: String): TermsOutcome {
        val outcome = session.withAccess { access ->
            val response = try {
                client.post(url("/v1/account/terms/accept")) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(AcceptTermsRequest.serializer(), AcceptTermsRequest(version)))
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            ApiResult.Ok(
                when {
                    response.status.isSuccess() -> runCatching { TermsOutcome.Accepted(json.decodeFromString(TermsStatusResponse.serializer(), text)) }.getOrElse { TermsOutcome.Refused }
                    response.status.value == 409 -> TermsOutcome.Outdated
                    else -> TermsOutcome.Refused
                }
            )
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: TermsOutcome.Unreachable
    }
}

/**
 * This person's terms-of-use state, in memory, read at sign-in and when the app comes back, cleared at sign-out
 * (2026-11-29). The server decides; this only lets the app ask once per launch and show what was accepted.
 * [bundledVersion] is the version this app shows and can accept.
 */
class TermsDirectory(private val gateway: TermsGateway, val bundledVersion: String = TermsVersions.CURRENT) {
    private val state = MutableStateFlow<TermsStatusResponse?>(null)
    val status: StateFlow<TermsStatusResponse?> = state.asStateFlow()

    private val asked = MutableStateFlow(false)

    /** Ask now: the server says the current terms are not accepted, and this launch hasn't asked yet. */
    val shouldAsk: Boolean get() = !asked.value && state.value?.let { !it.upToDate } == true

    suspend fun refresh() { gateway.status()?.let { state.value = it } }

    /** "Not now", or the screen was shown: don't ask again until the app starts again. */
    fun markAsked() { asked.value = true }

    suspend fun accept(): TermsOutcome {
        val outcome = gateway.accept(bundledVersion)
        if (outcome is TermsOutcome.Accepted) state.value = outcome.status
        asked.value = true
        return outcome
    }

    fun clear() { state.value = null; asked.value = false }
}
