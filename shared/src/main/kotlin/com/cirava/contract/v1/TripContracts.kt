package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Shared trips over Cirava's own API (docs/adr/0043).
 *
 * The shape here is the whole privacy argument made concrete: a trip on the wire is a
 * destination **label**, a state and an ETA. There is no coordinate, no encoded polyline,
 * no waypoint and no trail, because a viewer needs "on the way to the clinic, about twelve
 * minutes" and nothing more. Route geometry never leaves the device that planned it.
 *
 * Where the traveller *is* remains a separate question with a separate answer: the location
 * cloud, under its own grant. A trip share is not a location share, and neither implies the
 * other.
 */
@Serializable
data class SharedTripDto(
    val tripId: String,
    /** The traveller. A viewer resolves the name from the circle they already see. */
    val accountId: String,
    val state: String,
    val mode: String,
    val destinationLabel: String,
    @Serializable(InstantIso::class) val startedAt: Instant,
    @Serializable(InstantIso::class) val updatedAt: Instant,
    @Serializable(InstantIso::class) val etaAt: Instant? = null,
    /**
     * How the ETA was arrived at: [TripEtaSources]. Carried so a viewer is never shown a
     * derived guess as though a live route had produced it.
     */
    val etaSource: String? = null,
    @Serializable(InstantIso::class) val etaComputedAt: Instant? = null,
    val remainingSeconds: Int? = null,
    val remainingMeters: Int? = null,
    val progressFraction: Float? = null
)

/** Start a trip and, in the same call, choose who may see it. Sharing with nobody is allowed and normal. */
@Serializable
data class StartTripRequest(
    /** The device's own id for the trip, so a retry is the same trip and not a second one. */
    val tripId: String,
    val mode: String = RouteModes.DRIVE,
    val destinationLabel: String,
    @Serializable(InstantIso::class) val startedAt: Instant,
    /** The circles to share this one trip with. Each becomes a revocable, optionally expiring share. */
    val shareWith: List<String> = emptyList(),
    /** When the shares end by themselves. Null means they last until the trip does. */
    @Serializable(InstantIso::class) val shareUntil: Instant? = null,
    /**
     * The gathering this trip is to, when it is to one (docs/adr/0044). This is what lets the
     * gathering screen say "on their way" for the people who said they were coming, and it is
     * deliberately the *traveller's* own declaration: nothing is inferred from a coordinate or
     * a matching label, because a trip that happens to end near a venue is not a trip to it.
     *
     * It travels in this direction only. It is absent from [SharedTripDto], so a circle that
     * can see the trip does not thereby learn which gathering it is for — the invitation list
     * of an invite-only gathering is not the trip's audience.
     */
    val gatheringId: String? = null
)

/**
 * The traveller's own progress report. Upserted, so the server keeps one live row per trip
 * and no history of intermediate ETAs accumulates.
 */
@Serializable
data class UpdateTripRequest(
    val state: String,
    @Serializable(InstantIso::class) val updatedAt: Instant,
    @Serializable(InstantIso::class) val etaAt: Instant? = null,
    val etaSource: String? = null,
    @Serializable(InstantIso::class) val etaComputedAt: Instant? = null,
    val remainingSeconds: Int? = null,
    val remainingMeters: Int? = null,
    val progressFraction: Float? = null
)

@Serializable
data class TripResponse(val trip: SharedTripDto, @Serializable(InstantIso::class) val serverTime: Instant)

/** What one circle currently shows this viewer. Absent travellers are simply absent; no placeholder rows. */
@Serializable
data class CircleTripsResponse(
    val circleId: String,
    val trips: List<SharedTripDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

/** Trip states on the wire. Mirrors the domain's `TripState`; the wire keeps its own copy so a rename is a decision. */
object TripStates {
    const val PLANNED = "Planned"
    const val STARTED = "Started"
    const val ACTIVE = "Active"
    const val ARRIVING = "Arriving"
    const val COMPLETED = "Completed"
    const val CANCELLED = "Cancelled"
    const val ABANDONED = "Abandoned"
    const val FAILED = "Failed"
    val live = setOf(STARTED, ACTIVE, ARRIVING)
    val terminal = setOf(COMPLETED, CANCELLED, ABANDONED, FAILED)
    val all = live + terminal + PLANNED
}

object TripEtaSources {
    const val PLANNED_DURATION = "PlannedDuration"
    const val LIVE_ROUTE = "LiveRoute"
    const val DERIVED = "Derived"
    val all = setOf(PLANNED_DURATION, LIVE_ROUTE, DERIVED)
}

/** Why a trip call was refused. Finer than the HTTP code. */
object TripReasons {
    const val TRIP_NOT_FOUND = "TripNotFound"
    const val NOT_THE_TRAVELLER = "NotTheTraveller"
    const val TRIP_ALREADY_ENDED = "TripAlreadyEnded"
    const val INVALID_TRANSITION = "InvalidTransition"
    const val NO_TRIP_GRANT = "NoTripGrant"
}

object TripLimits {
    const val MAX_LABEL_LENGTH = 200
    const val MAX_SHARE_CIRCLES = 10

    /** How long a finished trip survives before the retention worker drops it. A trip is not history. */
    const val COMPLETED_RETENTION_MINUTES = 60L
}
