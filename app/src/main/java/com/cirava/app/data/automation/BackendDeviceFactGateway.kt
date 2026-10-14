package com.cirava.app.data.automation

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.contract.v1.PublishFactRequest
import com.cirava.contract.v1.PublishFactResponse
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

/**
 * `POST /v1/facts` — this phone telling the server what it observed about its own account.
 *
 * The request carries no circle and no coordinate. Which circles a fact reaches is the server's to
 * decide from the subject's Active memberships, and a place fact names its place by id only.
 */
class BackendDeviceFactGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : DeviceFactGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun publish(fact: ActivityFact): DeviceFactGateway.Result {
        val body = PublishFactRequest(
            factId = fact.factId,
            kind = fact.kind.name,
            at = fact.at,
            referenceId = fact.referenceId
        )
        val outcome = session.withAccess { access ->
            val response = try {
                client.post(baseUrl.trimEnd('/') + "/v1/facts") {
                    header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PublishFactRequest.serializer(), body))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) {
                // The status, not a parsed body. A refusal here is a programming error on this side
                // -- a kind a device may not publish, or a malformed fact -- and the log needs to say
                // which, not to be helpful to a person.
                return@withAccess ApiResult.Ok(DeviceFactGateway.Result.Refused("HTTP ${response.status.value}"))
            }
            val parsed = json.decodeFromString(PublishFactResponse.serializer(), response.bodyAsText())
            ApiResult.Ok(DeviceFactGateway.Result.Published(parsed.executed))
        }
        return when (outcome) {
            is AccountOutcome.Ok -> outcome.value
            AccountOutcome.Offline -> DeviceFactGateway.Result.Offline
            AccountOutcome.SignedOut -> DeviceFactGateway.Result.Refused("SignedOut")
            is AccountOutcome.Failed -> DeviceFactGateway.Result.Refused(outcome.message)
        }
    }
}

/** No backend on this build: observations are made and go nowhere, which is the honest local state. */
object NoDeviceFactGateway : DeviceFactGateway {
    override suspend fun publish(fact: ActivityFact) = DeviceFactGateway.Result.Offline
}
