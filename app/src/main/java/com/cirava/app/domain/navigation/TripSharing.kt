package com.cirava.app.domain.navigation

import com.cirava.app.domain.circle.CircleId
import java.time.Instant

/** What a viewer is told about somebody else's trip. A label, a state and an ETA — never a route. */
data class SharedTrip(
    val tripId: TripId,
    val traveller: com.cirava.app.domain.identity.AccountId,
    val state: TripState,
    val mode: TravelMode,
    val destinationLabel: String,
    val startedAt: Instant,
    val updatedAt: Instant,
    val eta: EtaSnapshot? = null,
    val remainingMeters: Int? = null,
    val progressFraction: Float? = null
) {
    /** Deliberately no coordinates to leak; the label is the only free text, so it is left out. */
    override fun toString(): String = "SharedTrip(id=${tripId.value}, state=$state, eta=${eta != null})"
}

/** Why a trip could not be shared or read. Each is something a person can be told. */
enum class TripShareError {
    NoNetwork,
    NotAuthorized,
    NotFound,
    AlreadyEnded,
    Rejected,
    Unavailable
}

sealed interface TripShareOutcome<out T> {
    data class Ok<T>(val value: T) : TripShareOutcome<T>
    data class Err(val error: TripShareError) : TripShareOutcome<Nothing>
}

/**
 * Sharing a trip with the circles its traveller chose (docs/adr/0043).
 *
 * The port is small on purpose: start a trip with its chosen audience, report progress,
 * withdraw one circle's view, and read what a circle currently shows. Nothing here carries
 * a coordinate or a polyline, because the server has nowhere to put one.
 */
interface TripSharingGateway {

    /** Announces a trip and who may see it. Idempotent on the trip's own id. */
    suspend fun start(trip: Trip, shareWith: List<CircleId>, shareUntil: Instant? = null): TripShareOutcome<Unit>

    /** The traveller's own progress report: state, ETA and how much is left. */
    suspend fun report(trip: Trip, eta: EtaSnapshot?, progress: TripProgress?): TripShareOutcome<Unit>

    /** Withdraws one circle's view while the trip continues. */
    suspend fun revoke(tripId: TripId, circleId: CircleId): TripShareOutcome<Unit>

    /** What this circle currently shows the signed-in person. */
    suspend fun tripsIn(circleId: CircleId): TripShareOutcome<List<SharedTrip>>
}

/**
 * The gateway where no backend is configured. Every call fails as unavailable rather than
 * pretending a trip was shared — a person who was told their family can see them must not
 * be wrong about that.
 */
object UnavailableTripSharingGateway : TripSharingGateway {
    override suspend fun start(trip: Trip, shareWith: List<CircleId>, shareUntil: Instant?): TripShareOutcome<Unit> =
        TripShareOutcome.Err(TripShareError.Unavailable)

    override suspend fun report(trip: Trip, eta: EtaSnapshot?, progress: TripProgress?): TripShareOutcome<Unit> =
        TripShareOutcome.Err(TripShareError.Unavailable)

    override suspend fun revoke(tripId: TripId, circleId: CircleId): TripShareOutcome<Unit> =
        TripShareOutcome.Err(TripShareError.Unavailable)

    override suspend fun tripsIn(circleId: CircleId): TripShareOutcome<List<SharedTrip>> =
        TripShareOutcome.Err(TripShareError.Unavailable)
}
