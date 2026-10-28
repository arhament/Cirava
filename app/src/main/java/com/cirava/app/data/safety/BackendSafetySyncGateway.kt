package com.cirava.app.data.safety

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.safety.Acknowledgement
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.RemoteSafetyState
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetySyncGateway
import com.cirava.app.domain.safety.SafetyWatch
import com.cirava.contract.v1.EndSafetySessionRequest
import com.cirava.contract.v1.RaiseSafetyAlertRequest
import com.cirava.contract.v1.ResolveSafetyAlertRequest
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SafetyAlertDto
import com.cirava.contract.v1.SafetyAlertResponse
import com.cirava.contract.v1.SafetySessionDto
import com.cirava.contract.v1.SafetySessionKinds
import com.cirava.contract.v1.SafetySessionResponse
import com.cirava.contract.v1.SafetyStateResponse
import com.cirava.contract.v1.StartSafetySessionRequest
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

/**
 * Safety through Cirava's backend (docs/adr/0045). The implementation ADR 0021 said did not exist.
 *
 * Two rules it keeps, both of them the point of the feature rather than details of it:
 *
 *  - **No coordinate crosses this boundary.** Not in a request, not in a response. A safety record is
 *    identifiers, times and states; where somebody is remains the location cloud's question under its
 *    own grant, so an alert cannot become a way around a location decision.
 *  - **A per-person delivery status is only ever the server's answer.** This class never invents one:
 *    an unreachable server leaves every recipient at [DeliveryStatus.AwaitingRemoteCapability], which
 *    is what "nothing has been attempted" honestly looks like.
 */
class BackendSafetySyncGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : SafetySyncGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun publish(alert: SafetyAlert, recipients: Set<AccountId>): Map<AccountId, DeliveryStatus> {
        val body = RaiseSafetyAlertRequest(
            alertId = alert.id.value,
            cause = if (alert.cause is SafetyAlertCause.MissedCheckIn) SafetyAlertCauses.MISSED_CHECK_IN else SafetyAlertCauses.HELP_REQUESTED,
            sessionId = (alert.cause as? SafetyAlertCause.MissedCheckIn)?.sessionId?.value,
            createdAt = alert.createdAt
        )
        val response = post(
            SafetyAlertResponse.serializer(),
            "/v1/circles/${alert.audience.value}/safety/alerts",
            RaiseSafetyAlertRequest.serializer(),
            body
        ) { it.alert.deliveries }
        // The server's own answer per person, or nothing attempted. Never a guess: telling somebody
        // their family has been alerted when nothing left the phone is the worst outcome this feature
        // has.
        return response?.mapNotNull { (who, status) ->
            runCatching { AccountId(who) to DeliveryStatus.valueOf(status) }.getOrNull()
        }?.toMap() ?: recipients.associateWith { DeliveryStatus.AwaitingRemoteCapability }
    }

    override suspend fun publishSession(session: SafetySession): Boolean {
        val body = StartSafetySessionRequest(
            sessionId = session.id.value,
            kind = if (session.kind is SafetySessionKind.Journey) SafetySessionKinds.JOURNEY else SafetySessionKinds.CHECK_IN,
            journeyLabel = (session.kind as? SafetySessionKind.Journey)?.destinationLabel,
            note = session.note,
            createdAt = session.createdAt,
            expectedUntil = session.expectedUntil,
            // What ends it on arrival (Phase 18, 18-A/18-B). The server had this half since `1be765a`
            // and nothing on the phone ever sent it, so arrival could not end a check-in.
            destinationPlaceId = (session.watching as? SafetyWatch.ArrivingAtPlace)?.placeId,
            tripId = (session.watching as? SafetyWatch.Trip)?.tripId
        )
        return post(
            SafetySessionResponse.serializer(),
            "/v1/circles/${session.audience.value}/safety/sessions",
            StartSafetySessionRequest.serializer(),
            body
        ) { true } == true
    }

    override suspend fun publishSessionEnd(session: SafetySession): Boolean = post(
        SafetySessionResponse.serializer(),
        "/v1/safety/sessions/${session.id.value}",
        EndSafetySessionRequest.serializer(),
        EndSafetySessionRequest(session.state.name)
    ) { true } == true

    override suspend fun acknowledge(alertId: SafetyAlertId): Boolean =
        postEmpty("/v1/safety/alerts/${alertId.value}/acknowledge")

    override suspend fun resolve(alertId: SafetyAlertId, resolution: SafetyAlertResolution): Boolean = post(
        SafetyAlertResponse.serializer(),
        "/v1/safety/alerts/${alertId.value}/resolve",
        ResolveSafetyAlertRequest.serializer(),
        ResolveSafetyAlertRequest(resolution.name)
    ) { true } == true

    override suspend fun state(circleId: CircleId): RemoteSafetyState? = call(
        SafetyStateResponse.serializer(),
        { access -> client.get(url("/v1/circles/${circleId.value}/safety")) { bearer(access) } }
    ) { body ->
        // A row this phone cannot make sense of is dropped rather than shown half-formed: a safety
        // record with a broken time is worse than one that is absent.
        RemoteSafetyState(
            sessions = body.sessions.mapNotNull { it.toSession() },
            alerts = body.alerts.mapNotNull { it.toAlert() }
        )
    }

    // ---- mapping -----------------------------------------------------------------------------------

    private fun SafetySessionDto.toSession(): SafetySession? = runCatching {
        SafetySession(
            id = SafetySessionId(sessionId),
            subject = AccountId(subjectId),
            audience = CircleId(circleId),
            kind = if (kind == SafetySessionKinds.JOURNEY) {
                SafetySessionKind.Journey(journeyLabel ?: return@runCatching null)
            } else {
                SafetySessionKind.CheckIn
            },
            note = note,
            createdAt = createdAt,
            expectedUntil = expectedUntil,
            state = SafetySessionState.valueOf(state),
            endedAt = endedAt,
            missedObservedAt = missedObservedAt
        )
    }.getOrNull()

    private fun SafetyAlertDto.toAlert(): SafetyAlert? = runCatching {
        SafetyAlert(
            id = SafetyAlertId(alertId),
            subject = AccountId(subjectId),
            audience = CircleId(circleId),
            cause = if (cause == SafetyAlertCauses.MISSED_CHECK_IN) {
                SafetyAlertCause.MissedCheckIn(SafetySessionId(sessionId ?: return@runCatching null))
            } else {
                SafetyAlertCause.HelpRequested
            },
            createdAt = createdAt,
            state = SafetyAlertState.valueOf(state),
            acknowledgements = acknowledgements.map { Acknowledgement(AccountId(it.accountId), it.at) },
            resolvedAt = resolvedAt,
            resolution = resolution?.let { SafetyAlertResolution.valueOf(it) },
            deliveries = deliveries.mapNotNull { (who, status) ->
                runCatching { AccountId(who) to DeliveryStatus.valueOf(status) }.getOrNull()
            }.toMap()
        )
    }.getOrNull()

    // ---- plumbing ----------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun postEmpty(path: String): Boolean {
        val outcome = session.withAccess { access ->
            val response = try {
                client.post(url(path)) { bearer(access); contentType(ContentType.Application.Json); setBody("{}") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            ApiResult.Ok(response.status.isSuccess())
        }
        return (outcome as? AccountOutcome.Ok)?.value == true
    }

    private suspend fun <B : Any, R, T> post(
        responseSerializer: KSerializer<R>,
        path: String,
        bodySerializer: KSerializer<B>,
        body: B,
        map: (R) -> T?
    ): T? = call(responseSerializer, { access ->
        client.post(url(path)) {
            bearer(access); contentType(ContentType.Application.Json)
            setBody(json.encodeToString(bodySerializer, body))
        }
    }, map)

    private suspend fun <B, T> call(
        serializer: KSerializer<B>,
        request: suspend (Secret) -> HttpResponse,
        map: (B) -> T?
    ): T? {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(null)
            val mapped = try {
                map(json.decodeFromString(serializer, response.bodyAsText()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value
    }
}
