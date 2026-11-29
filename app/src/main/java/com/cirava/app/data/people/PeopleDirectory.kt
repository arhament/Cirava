package com.cirava.app.data.people

import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.PersonNames
import com.cirava.contract.v1.PeopleResponse
import com.cirava.contract.v1.ProfileResponse
import com.cirava.contract.v1.UpdateProfileRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

sealed interface PeopleResult<out T> {
    data class Ok<T>(val value: T) : PeopleResult<T>
    data class Refused(val message: String) : PeopleResult<Nothing>
    data object Unreachable : PeopleResult<Nothing>
}

/** `/v1/people` and `/v1/account/profile` (docs/adr/0053). */
interface PeopleGateway {
    suspend fun people(): PeopleResult<PeopleResponse>
    suspend fun profile(): PeopleResult<ProfileResponse>
    suspend fun setDisplayName(name: String?): PeopleResult<ProfileResponse>
    /** Somebody's photo, when this person may see it (2026-11-29). */
    suspend fun photo(accountId: String): PeopleResult<ByteArray> = PeopleResult.Unreachable
    /** Your own photo: a JPEG the server re-encodes. Returns its new version. */
    suspend fun setPhoto(jpeg: ByteArray): PeopleResult<Long> = PeopleResult.Unreachable
    suspend fun removePhoto(): PeopleResult<Unit> = PeopleResult.Unreachable
}

class BackendPeopleGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : PeopleGateway {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun people() = call({ client.get(url("/v1/people")) { bearer(it) } }) { json.decodeFromString(PeopleResponse.serializer(), it) }

    override suspend fun profile() = call({ client.get(url("/v1/account/profile")) { bearer(it) } }) { json.decodeFromString(ProfileResponse.serializer(), it) }

    override suspend fun setDisplayName(name: String?) = call({
        client.put(url("/v1/account/profile")) {
            bearer(it)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateProfileRequest.serializer(), UpdateProfileRequest(name)))
        }
    }) { json.decodeFromString(ProfileResponse.serializer(), it) }

    override suspend fun photo(accountId: String): PeopleResult<ByteArray> = callBytes {
        client.get(url("/v1/people/" + java.net.URLEncoder.encode(accountId, "UTF-8") + "/photo")) { bearer(it) }
    }

    override suspend fun setPhoto(jpeg: ByteArray) = call({
        client.put(url("/v1/account/profile/photo")) { bearer(it); contentType(ContentType.Image.JPEG); setBody(jpeg) }
    }) { json.decodeFromString(com.cirava.contract.v1.PhotoResponse.serializer(), it).version }

    override suspend fun removePhoto() = call({ client.delete(url("/v1/account/profile/photo")) { bearer(it) } }) { }

    private suspend fun callBytes(request: suspend (Secret) -> HttpResponse): PeopleResult<ByteArray> {
        val outcome = session.withAccess { access ->
            val response = try { request(access) } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(PeopleResult.Refused(""))
            ApiResult.Ok(runCatching { PeopleResult.Ok(response.body<ByteArray>()) }.getOrElse { PeopleResult.Refused("") })
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: PeopleResult.Unreachable
    }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <T> call(request: suspend (Secret) -> HttpResponse, map: (String) -> T): PeopleResult<T> {
        val outcome = session.withAccess { access ->
            val response = try { request(access) } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withAccess ApiResult.Unreachable(e) }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            if (!response.status.isSuccess()) {
                val message = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
                return@withAccess ApiResult.Ok(PeopleResult.Refused(message?.takeIf { it.isNotBlank() } ?: "That couldn't be done. Try again."))
            }
            ApiResult.Ok(runCatching { PeopleResult.Ok(map(text)) }.getOrElse { PeopleResult.Refused("Cirava's answer could not be read. Try again.") })
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: PeopleResult.Unreachable
    }
}

/**
 * The names this person may see, kept in memory and published to [PersonNames.directory] so every
 * screen names people the same way. Refreshed on sign-in and when circles change; cleared at sign-out.
 */
class PeopleDirectory(private val gateway: PeopleGateway?) {
    private val mutableOwnName = MutableStateFlow<String?>(null)
    val ownName: StateFlow<String?> = mutableOwnName.asStateFlow()

    val available: Boolean get() = gateway != null

    suspend fun refresh() {
        val gateway = gateway ?: return
        (gateway.people() as? PeopleResult.Ok)?.value?.let { r ->
            PersonNames.directory = r.people.associate { AccountId(it.accountId) to it.displayName }
            refreshPhotos(gateway, r.photos)
        }
        (gateway.profile() as? PeopleResult.Ok)?.value?.let { mutableOwnName.value = it.displayName }
    }

    /**
     * Keeps exactly the photos the server listed (2026-11-29): one already held at the same version is kept, a new
     * or changed one is fetched, one no longer listed (they removed it, or left the circle) is dropped.
     */
    private suspend fun refreshPhotos(gateway: PeopleGateway, listed: Map<String, Long>) {
        val held = PersonPhotos.photos.value
        PersonPhotos.publish(listed.mapNotNull { (id, version) ->
            val kept = held[id]?.takeIf { it.version == version }
            val photo = kept ?: (gateway.photo(id) as? PeopleResult.Ok)?.value?.let { PersonPhotos.Photo(version, it) }
            photo?.let { id to it }
        }.toMap())
    }

    /** Sets this person's own photo from a prepared JPEG. Returns null on success, or what to tell them. */
    suspend fun setOwnPhoto(jpeg: ByteArray): UiText? = when (val r = gateway?.setPhoto(jpeg) ?: return res(R.string.people_no_server)) {
        is PeopleResult.Ok -> { refresh(); null }
        is PeopleResult.Refused -> r.message.takeIf { it.isNotBlank() }?.raw() ?: res(R.string.people_photo_refused)
        PeopleResult.Unreachable -> res(R.string.people_photo_unreachable)
    }

    suspend fun removeOwnPhoto(): UiText? = when (val r = gateway?.removePhoto() ?: return res(R.string.people_no_server)) {
        is PeopleResult.Ok -> { refresh(); null }
        is PeopleResult.Refused -> r.message.takeIf { it.isNotBlank() }?.raw() ?: res(R.string.people_photo_refused)
        PeopleResult.Unreachable -> res(R.string.people_photo_unreachable)
    }

    /** Sets this person's own name. Returns null on success, or what to tell them. */
    suspend fun setOwnName(name: String?): UiText? = when (val r = gateway?.setDisplayName(name) ?: return res(R.string.people_no_server)) {
        is PeopleResult.Ok -> { mutableOwnName.value = r.value.displayName; refresh(); null }
        is PeopleResult.Refused -> r.message.raw()
        PeopleResult.Unreachable -> res(R.string.people_unreachable_name_unchanged)
    }

    fun clear() {
        PersonNames.directory = emptyMap()
        PersonPhotos.clear()
        mutableOwnName.value = null
    }

    companion object {
        /** Who stands where in [me]'s circles. The names this person may see change exactly when this does. */
        @OptIn(ExperimentalCoroutinesApi::class)
        fun standings(circles: CircleRepository, me: AccountId): Flow<Set<String>> =
            circles.observeCirclesFor(me).map { list -> list.map { it.id } }.distinctUntilChanged().flatMapLatest { ids ->
                if (ids.isEmpty()) flowOf(emptySet())
                else combine(ids.map { id -> circles.observeMemberships(id).map { all -> all.map { m -> listOf(id.value, m.accountId.value, m.state.name, m.role.name).joinToString(":") } } }) { it.toList().flatten().toSet() }
            }.distinctUntilChanged()
    }
}
