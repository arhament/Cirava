package com.cirava.app.data.driving

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingPresenceGateway
import com.cirava.app.domain.driving.MemberDriving
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.CircleDrivingResponse
import com.cirava.contract.v1.DrivingPresenceRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.time.Instant

/** Driving presence through Cirava's backend: `PUT /v1/driving/presence` and `GET /v1/circles/{id}/driving`. */
class BackendDrivingPresenceGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : DrivingPresenceGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun publish(circleId: CircleId?, active: Boolean, since: Instant?): Boolean {
        val body = json.encodeToString(DrivingPresenceRequest.serializer(), DrivingPresenceRequest(circleId?.value, active, since))
        val outcome = session.withAccess { access ->
            val response = try {
                client.put(url("/v1/driving/presence")) { bearer(access); contentType(ContentType.Application.Json); setBody(body) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            ApiResult.Ok(response.status.isSuccess())
        }
        return (outcome as? AccountOutcome.Ok)?.value == true
    }

    override suspend fun circle(circleId: CircleId): List<MemberDriving>? {
        val outcome = session.withAccess { access ->
            val response = try {
                client.get(url("/v1/circles/${circleId.value}/driving")) { bearer(access) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(null)
            val parsed = runCatching { json.decodeFromString(CircleDrivingResponse.serializer(), response.bodyAsText()) }.getOrNull()
            ApiResult.Ok(parsed?.members?.map { MemberDriving(AccountId(it.accountId), it.active, it.since) })
        }
        return (outcome as? AccountOutcome.Ok)?.value
    }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }
}
