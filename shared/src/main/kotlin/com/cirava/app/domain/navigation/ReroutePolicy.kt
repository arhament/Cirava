package com.cirava.app.domain.navigation

import java.time.Duration
import java.time.Instant

/** Why a reroute is being asked for — or the reason Cirava is refusing to ask. */
enum class RerouteReason {
    /** The person is far enough from the route, for long enough, that the route no longer describes their journey. */
    OffRoute,

    /** The destination itself changed; the old route is meaningless. */
    DestinationChanged,

    /** The route was computed so long ago that its duration is no longer worth carrying. */
    RouteStale
}

sealed interface RerouteDecision {
    /** Ask the provider for a new route, for this reason. */
    data class Reroute(val reason: RerouteReason) : RerouteDecision

    /** Do not ask, and why — so a surface or a test can say which guard held. */
    data class Hold(val because: HoldReason) : RerouteDecision

    enum class HoldReason {
        /** Still on the route, within the deviation threshold. */
        OnRoute,

        /** Off the route, but not yet for long enough to be sure it is not GPS noise. */
        NotYetPersistent,

        /** A reroute happened recently; the cooldown has not elapsed. */
        Cooldown,

        /** The trip is not in a state that reroutes (planned, arriving or finished). */
        NotTravelling,

        /** Too many reroutes on this trip already — a runaway loop is capped rather than billed. */
        BudgetSpent
    }
}

/**
 * When Cirava may spend a route request, and — mostly — when it may not.
 *
 * Every guard here exists because the alternative costs real money on a per-request SKU
 * and drains the battery: a deviation threshold so GPS noise is not a reroute, a
 * persistence requirement so one bad fix is not either, a cooldown so a person weaving
 * around the threshold cannot trigger a storm, and a hard cap per trip so no bug can bill
 * indefinitely (docs/adr/0043, phase brief §14 and §26).
 *
 * The policy is a pure function of evidence the caller already has, so "does jitter cause
 * a storm?" is a test rather than a hope.
 */
data class ReroutePolicy(
    /** Distance from the route beyond which the route is considered wrong. */
    val deviationMeters: Int = 120,
    /** How long the deviation must persist before spending a request. */
    val persistence: Duration = Duration.ofSeconds(30),
    /** Minimum gap between two reroutes of the same trip. */
    val cooldown: Duration = Duration.ofMinutes(2),
    /** A route older than this is worth recomputing even while on it. */
    val routeMaxAge: Duration = Duration.ofMinutes(30),
    /** Hard cap on reroutes per trip. */
    val maxPerTrip: Int = 8
) {
    init {
        require(deviationMeters > 0) { "a deviation threshold must be positive" }
        require(!persistence.isNegative) { "persistence cannot be negative" }
        require(!cooldown.isNegative) { "a cooldown cannot be negative" }
        require(maxPerTrip >= 0) { "a per-trip cap cannot be negative" }
    }

    /**
     * [offRouteSince] is when the caller first saw a deviation beyond [deviationMeters]
     * that has not since recovered; null means "currently on the route". Keeping that in
     * the caller's hands makes this function total and free of hidden state.
     */
    fun decide(
        trip: Trip,
        progress: TripProgress,
        offRouteSince: Instant?,
        now: Instant,
        destinationChanged: Boolean = false
    ): RerouteDecision {
        if (destinationChanged) {
            // A new destination invalidates the route outright; only the hard cap still applies.
            return if (trip.rerouteCount >= maxPerTrip) RerouteDecision.Hold(RerouteDecision.HoldReason.BudgetSpent)
            else RerouteDecision.Reroute(RerouteReason.DestinationChanged)
        }
        if (trip.state != TripState.Active) return RerouteDecision.Hold(RerouteDecision.HoldReason.NotTravelling)
        if (trip.rerouteCount >= maxPerTrip) return RerouteDecision.Hold(RerouteDecision.HoldReason.BudgetSpent)

        val sinceLast = Duration.between(trip.routeComputedAt, now)
        val cooling = sinceLast < cooldown

        val deviating = progress.offRouteMeters > deviationMeters
        if (deviating) {
            val since = offRouteSince ?: return RerouteDecision.Hold(RerouteDecision.HoldReason.NotYetPersistent)
            if (Duration.between(since, now) < persistence) return RerouteDecision.Hold(RerouteDecision.HoldReason.NotYetPersistent)
            return if (cooling) RerouteDecision.Hold(RerouteDecision.HoldReason.Cooldown)
            else RerouteDecision.Reroute(RerouteReason.OffRoute)
        }

        if (sinceLast >= routeMaxAge && !cooling) return RerouteDecision.Reroute(RerouteReason.RouteStale)
        return RerouteDecision.Hold(RerouteDecision.HoldReason.OnRoute)
    }

    /**
     * Tracks the start of a deviation across readings. Returns the instant the current
     * deviation began, or null once the person is back within the threshold — the single
     * piece of state [decide] needs, kept here so callers do not each invent it.
     */
    fun offRouteSince(previous: Instant?, progress: TripProgress, now: Instant): Instant? =
        if (progress.offRouteMeters > deviationMeters) previous ?: now else null

    companion object {
        val InitialDefaults = ReroutePolicy()
    }
}
