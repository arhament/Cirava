package com.cirava.app.domain.navigation

import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationFreshness
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/** Where an ETA's number came from. The person is entitled to know which of these they are reading. */
enum class EtaSource {
    /** The duration the route was planned with, carried forward. Honest before the first fix; weak after. */
    PlannedDuration,

    /** A duration the provider computed for the remaining route, traffic included where it offers it. */
    LiveRoute,

    /** Derived on the device from remaining distance and the planned pace, because no fresh provider answer exists. */
    Derived
}

/**
 * An arrival time **and** when it was worked out. The two travel together because an ETA
 * without an age is the thing this phase must not ship: a number computed twenty minutes
 * ago looks exactly like a number computed now, and only one of them is worth trusting
 * (docs/adr/0043).
 *
 * Freshness reuses the location vocabulary (`Live / Recent / Aging / Stale`) so "how
 * current is this?" has one meaning across Cirava.
 */
data class EtaSnapshot(
    val arrivalAt: Instant,
    val computedAt: Instant,
    val source: EtaSource,
    /** The remaining travel time this arrival was derived from. */
    val remaining: Duration
) {
    init {
        require(!remaining.isNegative) { "remaining travel time cannot be negative" }
    }

    fun age(now: Instant): Duration = Duration.between(computedAt, now).let { if (it.isNegative) Duration.ZERO else it }

    fun freshness(now: Instant, policy: FreshnessPolicy = FreshnessPolicy.InitialDefaults): LocationFreshness =
        policy.classify(age(now).toKotlinDuration())

    /**
     * A stale ETA is not shown as a time. Past `Aging` the honest answer is the age, not
     * the arrival, so the surface asks this rather than formatting [arrivalAt] regardless.
     */
    fun isPresentable(now: Instant, policy: FreshnessPolicy = FreshnessPolicy.InitialDefaults): Boolean =
        freshness(now, policy) != LocationFreshness.Stale

    override fun toString(): String = "EtaSnapshot(source=$source, remaining=$remaining, computedAt=$computedAt)"
}

/**
 * Builds ETAs. Separated from [RoutePlan] because a route's duration is a planning fact
 * that never changes, while an ETA is a live claim that ages — the distinction §13 of the
 * phase brief asks for.
 */
object Eta {

    /** Before departure: the planned duration is all Cirava knows, and it says so. */
    fun fromPlan(route: RoutePlan, now: Instant): EtaSnapshot = EtaSnapshot(
        arrivalAt = now.plus(route.duration),
        computedAt = now,
        source = EtaSource.PlannedDuration,
        remaining = route.duration
    )

    /** A provider's own remaining duration, which is the best answer available. */
    fun fromProvider(remaining: Duration, now: Instant): EtaSnapshot = EtaSnapshot(
        arrivalAt = now.plus(remaining),
        computedAt = now,
        source = EtaSource.LiveRoute,
        remaining = remaining
    )

    /**
     * No fresh provider answer: scale the remaining route distance by the pace the route
     * was planned at. Cheap, offline, and clearly labelled [EtaSource.Derived] so it is
     * never mistaken for a traffic-aware figure. Returns null for a zero-length route,
     * where there is no pace to scale by.
     */
    fun derive(route: RoutePlan, progress: TripProgress, now: Instant): EtaSnapshot? {
        if (route.distanceMeters <= 0 || route.duration.isZero) return null
        val secondsPerMetre = route.duration.seconds.toDouble() / route.distanceMeters.toDouble()
        val remainingSeconds = (progress.metresRemaining * secondsPerMetre).toLong().coerceAtLeast(0)
        val remaining = Duration.ofSeconds(remainingSeconds)
        return EtaSnapshot(
            arrivalAt = now.plus(remaining),
            computedAt = now,
            source = EtaSource.Derived,
            remaining = remaining
        )
    }
}
