package com.cirava.app.data.trust

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.BlockRequest
import com.cirava.contract.v1.BlockResponse
import com.cirava.contract.v1.BlockedPeopleResponse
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.time.Instant

/** Someone this person blocked (2026-11-29). [name] only while the server still shows it to them. */
data class BlockedPerson(val account: AccountId, val name: String?, val since: Instant)

sealed interface BlockOutcome {
    /** [stoppedSharingIn]: how many of this person's location grants to them the block ended. */
    data class Done(val stoppedSharingIn: Int = 0) : BlockOutcome
    data object Refused : BlockOutcome
    /** Nothing changed: offline or the server unreachable. */
    data object Unreachable : BlockOutcome
    data object NoServer : BlockOutcome
}

/** `/v1/blocks`. */
interface BlockGateway {
    suspend fun block(account: AccountId): Pair<BlockOutcome, BlockResponse?>
    suspend fun unblock(account: AccountId): BlockOutcome
    suspend fun list(): List<BlockedPerson>?

    object None : BlockGateway {
        override suspend fun block(account: AccountId) = BlockOutcome.NoServer to null
        override suspend fun unblock(account: AccountId) = BlockOutcome.NoServer
        override suspend fun list(): List<BlockedPerson>? = null
    }
}

class BackendBlockGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : BlockGateway {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private fun url(path: String) = baseUrl.trimEnd('/') + path
    private fun HttpRequestBuilder.bearer(access: Secret) = header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())

    /** One call: the body when it worked, Refused when the server said no, Unreachable when there was no answer. */
    private suspend fun call(request: suspend (Secret) -> HttpResponse): Pair<BlockOutcome, String?> {
        val outcome = session.withAccess { access ->
            val response = try { request(access) } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            ApiResult.Ok(if (response.status.isSuccess()) (BlockOutcome.Done() as BlockOutcome) to text else (BlockOutcome.Refused as BlockOutcome) to null)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: (BlockOutcome.Unreachable to null)
    }

    override suspend fun block(account: AccountId): Pair<BlockOutcome, BlockResponse?> {
        val (outcome, body) = call { a ->
            client.post(url("/v1/blocks")) { bearer(a); contentType(ContentType.Application.Json); setBody(json.encodeToString(BlockRequest.serializer(), BlockRequest(account.value))) }
        }
        val response = body?.let { runCatching { json.decodeFromString(BlockResponse.serializer(), it) }.getOrNull() }
        return (if (outcome is BlockOutcome.Done) BlockOutcome.Done(response?.stoppedSharingIn ?: 0) else outcome) to response
    }

    override suspend fun unblock(account: AccountId): BlockOutcome =
        call { a -> client.delete(url("/v1/blocks/" + java.net.URLEncoder.encode(account.value, "UTF-8"))) { bearer(a) } }.first

    override suspend fun list(): List<BlockedPerson>? {
        val (outcome, body) = call { a -> client.get(url("/v1/blocks")) { bearer(a) } }
        if (outcome !is BlockOutcome.Done || body == null) return null
        return runCatching { json.decodeFromString(BlockedPeopleResponse.serializer(), body).people.map { BlockedPerson(AccountId(it.accountId), it.displayName, it.since) } }.getOrNull()
    }
}

/**
 * The people this person blocked, in memory, refreshed with the people directory and cleared at sign-out (2026-11-29).
 * The server decides everything; this list only lets screens say "You blocked Sam" and offer Unblock. [afterChange]
 * refreshes what a block changes elsewhere (photos, and the location grants the block ended).
 */
class BlockDirectory(private val gateway: BlockGateway, private val afterChange: suspend () -> Unit = {}) {
    private val state = MutableStateFlow<List<BlockedPerson>>(emptyList())
    val blocked: StateFlow<List<BlockedPerson>> = state.asStateFlow()

    fun isBlocked(account: AccountId): Boolean = state.value.any { it.account == account }

    suspend fun refresh() { gateway.list()?.let { state.value = it } }

    suspend fun block(account: AccountId, name: String?): BlockOutcome {
        val (outcome, _) = gateway.block(account)
        if (outcome is BlockOutcome.Done) {
            if (!isBlocked(account)) state.value = listOf(BlockedPerson(account, name, Instant.now())) + state.value
            runCatching { afterChange() }
            refresh()
        }
        return outcome
    }

    suspend fun unblock(account: AccountId): BlockOutcome {
        val outcome = gateway.unblock(account)
        if (outcome is BlockOutcome.Done) {
            state.value = state.value.filterNot { it.account == account }
            runCatching { afterChange() }
            refresh()
        }
        return outcome
    }

    fun clear() { state.value = emptyList() }
}
