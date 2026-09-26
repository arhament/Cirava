package com.cirava.app.data.navigation

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.SharedTrip
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.Trip
import com.cirava.app.domain.navigation.TripId
import com.cirava.app.domain.navigation.TripProgress
import com.cirava.app.domain.navigation.TripShareError
import com.cirava.app.domain.navigation.TripShareOutcome
import com.cirava.app.domain.navigation.TripSharingGateway
import com.cirava.app.domain.navigation.TripState
import com.cirava.contract.v1.CircleTripsResponse
import com.cirava.contract.v1.SharedTripDto
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TripReasons
import com.cirava.contract.v1.UpdateTripRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant

/**
 * Trip sharing through Cirava's backend (docs/adr/0043).
 *
 * The conversion is where the privacy promise is kept in code: a [Trip] holds a
 * destination coordinate and an encoded route, and neither has a field to travel in. What
 * goes out is the label the person chose, the state, and the ETA — so a reader of the
 * network trace learns no more than the people the traveller shared with.
 */
class BackendTripSharingGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : TripSharingGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun start(trip: Trip, shareWith: List<CircleId>, shareUntil: Instant?): TripShareOutcome<Unit> {
        val body = StartTripRequest(
            tripId = trip.id.value,
            mode = trip.route.mode.wire(),
            destinationLabel = trip.destination.label,
            startedAt = trip.startedAt ?: trip.plannedAt,
            shareWith = shareWith.map { it.value },
            shareUntil = shareUntil,
            // The destination already knows whether it is a gathering's venue, so the link needs
            // no separate plumbing through the trip flow (docs/adr/0044).
            gatheringId = trip.destination.gatheringId
        )
        return unit { access ->
            client.post(url("/v1/trips")) {
                bearer(access); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(StartTripRequest.serializer(), body))
            }
        }
    }

    override suspend fun report(trip: Trip, eta: EtaSnapshot?, progress: TripProgress?): TripShareOutcome<Unit> {
        val body = UpdateTripRequest(
            state = trip.state.name,
            updatedAt = eta?.computedAt ?: trip.startedAt ?: trip.plannedAt,
            etaAt = eta?.arrivalAt,
            etaSource = eta?.source?.name,
            etaComputedAt = eta?.computedAt,
            remainingSeconds = eta?.remaining?.seconds?.toInt(),
            remainingMeters = progress?.metresRemaining,
            progressFraction = progress?.fractionTravelled?.toFloat()
        )
        return unit { access ->
            client.post(url("/v1/trips/${trip.id.value}/progress")) {
                bearer(access); contentType(ContentType.Application.Json)
                setBody(json.encodeToString(UpdateTripRequest.serializer(), body))
            }
        }
    }

    override suspend fun revoke(tripId: TripId, circleId: CircleId): TripShareOutcome<Unit> = unit { access ->
        client.delete(url("/v1/trips/${tripId.value}/shares/${circleId.value}")) { bearer(access) }
    }

    override suspend fun tripsIn(circleId: CircleId): TripShareOutcome<List<SharedTrip>> {
        val outcome = session.withAccess { access ->
            val response = try {
                client.get(url("/v1/circles/${circleId.value}/trips")) { bearer(access) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(TripShareOutcome.Err(response.toError()))
            val trips = try {
                json.decodeFromString(CircleTripsResponse.serializer(), response.bodyAsText()).trips.mapNotNull { it.toSharedTrip() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A body Cirava cannot read is the service's failure, not an empty circle: saying
                // "nobody is travelling" when the answer is unknown would be the wrong lie.
                return@withAccess ApiResult.Ok(TripShareOutcome.Err(TripShareError.Unavailable))
            }
            ApiResult.Ok(TripShareOutcome.Ok(trips))
        }
        return outcome.orError()
    }

    // ---- plumbing --------------------------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun io.ktor.client.request.HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    /** A call whose only interesting answer is whether it worked. */
    private suspend fun unit(call: suspend (Secret) -> HttpResponse): TripShareOutcome<Unit> {
        val outcome = session.withAccess { access ->
            val response = try {
                call(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            ApiResult.Ok(
                if (response.status.isSuccess()) TripShareOutcome.Ok(Unit)
                else TripShareOutcome.Err(response.toError())
            )
        }
        return outcome.orError()
    }

    private fun <T> AccountOutcome<TripShareOutcome<T>>.orError(): TripShareOutcome<T> = when (this) {
        is AccountOutcome.Ok -> value
        AccountOutcome.Offline -> TripShareOutcome.Err(TripShareError.NoNetwork)
        AccountOutcome.SignedOut -> TripShareOutcome.Err(TripShareError.NotAuthorized)
        is AccountOutcome.Failed -> TripShareOutcome.Err(TripShareError.Unavailable)
    }

    private suspend fun HttpResponse.toError(): TripShareError {
        val reason = runCatching {
            json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.jsonObject?.get("reason")?.jsonPrimitive?.content
        }.getOrNull()
        return when (reason) {
            TripReasons.TRIP_NOT_FOUND -> TripShareError.NotFound
            TripReasons.TRIP_ALREADY_ENDED -> TripShareError.AlreadyEnded
            TripReasons.INVALID_TRANSITION -> TripShareError.Rejected
            TripReasons.NOT_THE_TRAVELLER, TripReasons.NO_TRIP_GRANT -> TripShareError.NotAuthorized
            else -> when (status.value) {
                401, 403 -> TripShareError.NotAuthorized
                404 -> TripShareError.NotFound
                409 -> TripShareError.AlreadyEnded
                400 -> TripShareError.Rejected
                else -> TripShareError.Unavailable
            }
        }
    }

    /** A row Cirava cannot read is dropped rather than shown half-formed. */
    private fun SharedTripDto.toSharedTrip(): SharedTrip? = runCatching {
        val remaining = remainingSeconds?.let { Duration.ofSeconds(it.toLong()) }
        SharedTrip(
            tripId = TripId(tripId),
            traveller = AccountId(accountId),
            state = TripState.valueOf(state),
            mode = mode.toTravelMode(),
            destinationLabel = destinationLabel,
            startedAt = startedAt,
            updatedAt = updatedAt,
            eta = if (etaAt != null && etaSource != null && etaComputedAt != null && remaining != null) {
                EtaSnapshot(etaAt!!, etaComputedAt!!, EtaSource.valueOf(etaSource!!), remaining)
            } else null,
            remainingMeters = remainingMeters,
            progressFraction = progressFraction
        )
    }.getOrNull()

    private companion object {
        fun TravelMode.wire(): String = BackendRoutePlanningGateway.run { this@wire.wire() }
        fun String.toTravelMode(): TravelMode = BackendRoutePlanningGateway.run { this@toTravelMode.toTravelMode() }
    }
}
