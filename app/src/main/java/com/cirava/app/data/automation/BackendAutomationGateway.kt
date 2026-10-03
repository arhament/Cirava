package com.cirava.app.data.automation

import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.automation.AutomationDraft
import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationRule
import com.cirava.app.domain.automation.AutomationRun
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.automation.AutomationWire
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.core.security.Secret
import com.cirava.contract.v1.AutomationDto
import com.cirava.contract.v1.AutomationExecutionsResponse
import com.cirava.contract.v1.AutomationResponseBody
import com.cirava.contract.v1.AutomationsResponse
import com.cirava.contract.v1.CreateAutomationRequest
import com.cirava.contract.v1.SetAutomationEnabledRequest
import com.cirava.contract.v1.UpdateAutomationRequest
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
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/**
 * Automation through Cirava's backend (docs/adr/0046).
 *
 * The translation is `AutomationWire`, in `shared`, so the rule this phone sends and the rule the
 * server evaluates are the same object encoded once. The JSON configuration here is deliberately
 * ordinary — kotlinx's default `type` discriminator and nothing else — because Checkpoint F found
 * that a wire format needing non-default settings is a wire format with a trap in it: the first
 * client that forgot got a flat 400 with no hint why.
 *
 * A response this client cannot decode is [AutomationSync.Refused], never a silent empty list. A rule
 * the server describes in terms this build does not know is a rule this build must not pretend to
 * show, because the person would then edit a rule they were seeing wrong.
 */
class BackendAutomationGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : AutomationGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun mine(): AutomationSync<List<AutomationRule>> =
        call(AutomationsResponse.serializer(), { access -> client.get(url("/v1/automations")) { bearer(access) } }) { it.automations.toRules() }

    override suspend fun inCircle(circleId: String): AutomationSync<List<AutomationRule>> =
        call(AutomationsResponse.serializer(), { access -> client.get(url("/v1/circles/$circleId/automations")) { bearer(access) } }) { it.automations.toRules() }

    override suspend fun create(id: String, draft: AutomationDraft): AutomationSync<AutomationRule> {
        val body = CreateAutomationRequest(
            automationId = id,
            circleId = draft.circleId,
            subjectId = draft.subjectId,
            trigger = AutomationWire.encode(draft.trigger),
            conditions = draft.conditions.map(AutomationWire::encode),
            action = AutomationWire.encode(draft.action),
            cooldownSeconds = draft.cooldownSeconds
        )
        return call(
            AutomationResponseBody.serializer(),
            { access ->
                client.post(url("/v1/automations")) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateAutomationRequest.serializer(), body))
                }
            }
        ) { it.automation.toRule() }
    }

    override suspend fun update(id: String, ifVersion: Int, draft: AutomationDraft): AutomationSync<AutomationRule> {
        val body = UpdateAutomationRequest(
            ifVersion = ifVersion,
            trigger = AutomationWire.encode(draft.trigger),
            conditions = draft.conditions.map(AutomationWire::encode),
            action = AutomationWire.encode(draft.action),
            cooldownSeconds = draft.cooldownSeconds
        )
        return call(
            AutomationResponseBody.serializer(),
            { access ->
                client.post(url("/v1/automations/$id")) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(UpdateAutomationRequest.serializer(), body))
                }
            }
        ) { it.automation.toRule() }
    }

    override suspend fun setEnabled(id: String, enabled: Boolean): AutomationSync<AutomationRule> = call(
        AutomationResponseBody.serializer(),
        { access ->
            client.post(url("/v1/automations/$id/enabled")) {
                bearer(access); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(SetAutomationEnabledRequest.serializer(), SetAutomationEnabledRequest(enabled)))
            }
        }
    ) { it.automation.toRule() }

    override suspend fun delete(id: String): AutomationSync<Unit> =
        callUnit { access -> client.delete(url("/v1/automations/$id")) { bearer(access) } }

    override suspend fun executions(id: String): AutomationSync<List<AutomationRun>> = call(
        AutomationExecutionsResponse.serializer(),
        { access -> client.get(url("/v1/automations/$id/executions")) { bearer(access) } }
    ) { response ->
        response.executions.map { AutomationRun(it.automationId, it.version, it.factId, it.outcome, it.depth, it.at) }
    }

    // ---- plumbing ---------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(io.ktor.http.HttpHeaders.Authorization, "Bearer ${access.expose()}")
    }

    /**
     * One request, with every outcome kept distinct.
     *
     * "Offline" and "refused" lead to different sentences and different buttons, and collapsing them
     * is how an app tells somebody their rule was rejected when the lift simply had no signal.
     */
    private suspend fun <B, T> call(
        serializer: KSerializer<B>,
        request: suspend (Secret) -> HttpResponse,
        map: (B) -> T?
    ): AutomationSync<T> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess com.cirava.app.data.identity.ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) {
                return@withAccess refusal(response.status.value, reasonOf(response.bodyAsText()))
            }
            val decoded = runCatching { json.decodeFromString(serializer, response.bodyAsText()) }.getOrNull()
                // A response this build cannot read is a refusal, never an empty success: a rule
                // described in terms this version does not know must not be shown as if understood.
                ?: return@withAccess refusal(response.status.value, "AutomationUnreadable")
            com.cirava.app.data.identity.ApiResult.Ok(decoded)
        }
        return when (outcome) {
            is AccountOutcome.Ok -> map(outcome.value)?.let { AutomationSync.Ok(it) }
                ?: AutomationSync.Refused("AutomationUnreadable")
            AccountOutcome.Offline -> AutomationSync.Offline
            AccountOutcome.SignedOut -> AutomationSync.SignedOut
            is AccountOutcome.Failed -> AutomationSync.Refused(outcome.message)
        }
    }

    private suspend fun callUnit(request: suspend (Secret) -> HttpResponse): AutomationSync<Unit> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess com.cirava.app.data.identity.ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
                return@withAccess refusal(response.status.value, reasonOf(response.bodyAsText()))
            }
            // A delete of something already gone is a success: the person's intent is satisfied, and
            // reporting an error would make them try again at something that cannot be done twice.
            com.cirava.app.data.identity.ApiResult.Ok(Unit)
        }
        return when (outcome) {
            is AccountOutcome.Ok -> AutomationSync.Ok(Unit)
            AccountOutcome.Offline -> AutomationSync.Offline
            AccountOutcome.SignedOut -> AutomationSync.SignedOut
            is AccountOutcome.Failed -> AutomationSync.Refused(outcome.message)
        }
    }

    /** A refusal carrying only the status and the reason code — never the server's prose. */
    private fun refusal(status: Int, reason: String) = com.cirava.app.data.identity.ApiResult.Refused(
        status = status, code = status.toString(), reason = reason, message = "", retryAfterSeconds = null
    )

    /** The reason code out of an error envelope, or a generic one. Never the server's prose. */
    private fun reasonOf(body: String): String =
        Regex("\"reason\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: "AutomationRefused"

    private fun List<AutomationDto>.toRules(): List<AutomationRule> = mapNotNull { it.toRule() }

    private fun AutomationDto.toRule(): AutomationRule? =
        AutomationWire.decode(this)?.let { AutomationRule(it, enabled, version, updatedAt) }
}
