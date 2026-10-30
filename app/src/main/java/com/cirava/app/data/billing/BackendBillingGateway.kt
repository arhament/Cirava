package com.cirava.app.data.billing

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.EntitlementsResponse
import com.cirava.contract.v1.RegisterPurchaseRequest
import com.cirava.contract.v1.SetFamilyCircleRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Membership on the server (docs/adr/0052): the server alone decides who has Plus. */
interface BillingGateway {
    suspend fun entitlements(): BillingResult<EntitlementsResponse>

    /** A purchase Play just reported, for the server to verify with Play and bind to this account. */
    suspend fun register(productId: String, purchaseToken: String, familyCircleId: String?): BillingResult<EntitlementsResponse>

    suspend fun setFamilyCircle(circleId: String?): BillingResult<EntitlementsResponse>
}

sealed interface BillingResult<out T> {
    data class Ok<T>(val value: T) : BillingResult<T>
    /** [reason] is the server's `BillingReasons` value when it gave one. */
    data class Refused(val message: String, val reason: String?) : BillingResult<Nothing>
    data object Unreachable : BillingResult<Nothing>
}

/** `/v1/billing/…`. Purchase tokens pass through to the server and are never logged or stored here. */
class BackendBillingGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : BillingGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun entitlements() =
        call({ client.get(url("/v1/billing/entitlements")) { bearer(it) } }) { json.decodeFromString(EntitlementsResponse.serializer(), it) }

    override suspend fun register(productId: String, purchaseToken: String, familyCircleId: String?) = call({
        client.post(url("/v1/billing/purchases")) {
            bearer(it)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(RegisterPurchaseRequest.serializer(), RegisterPurchaseRequest(productId, purchaseToken, familyCircleId)))
        }
    }) { json.decodeFromString(EntitlementsResponse.serializer(), it) }

    override suspend fun setFamilyCircle(circleId: String?) = call({
        client.put(url("/v1/billing/family")) {
            bearer(it)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SetFamilyCircleRequest.serializer(), SetFamilyCircleRequest(circleId)))
        }
    }) { json.decodeFromString(EntitlementsResponse.serializer(), it) }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <T> call(request: suspend (Secret) -> HttpResponse, map: (String) -> T): BillingResult<T> {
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
                return@withAccess ApiResult.Ok(BillingResult.Refused(message, error?.get("reason")?.jsonPrimitive?.contentOrNull))
            }
            val mapped: BillingResult<T> = try {
                BillingResult.Ok(map(text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BillingResult.Refused("Cirava's answer could not be read. Try again.", null)
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: BillingResult.Unreachable
    }
}
