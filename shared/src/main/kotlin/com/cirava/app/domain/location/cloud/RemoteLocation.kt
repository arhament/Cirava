package com.cirava.app.domain.location.cloud

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSource
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.toKotlinDuration

/**
 * Another person's location as the server last told this device (docs/adr/0038):
 * exactly the fields a map needs to be honest and nothing about their device.
 *
 * Two clocks, kept apart on purpose: [capturedAt] is the publishing device's own
 * account of when the fix happened; [serverReceivedAt] is when Cirava's backend took
 * it. Freshness is always measured from capture, by the reader, against the reader's
 * clock — a request that succeeds proves nothing about how old the position is.
 *
 * [deviceSeq] and [serverReceivedAt] together order events: a later one never yields to
 * an earlier one, whatever order the network delivered them in ([isNewerThan]).
 */
data class RemoteLocation(
    val subject: AccountId,
    val coordinate: Coordinate,
    val capturedAt: Instant,
    val serverReceivedAt: Instant,
    val accuracyMeters: Float?,
    val precision: LocationPrecision,
    val source: LocationSource,
    val mocked: Boolean,
    val speedMps: Float?,
    val bearingDegrees: Float?,
    val deviceSeq: Long,
    /**
     * What this member's phone said it was doing (docs/adr/0046). Null when it did not say — which
     * is a real answer and must not be rendered as Stationary.
     *
     * Carried on the same object as the position because it arrives under the same grant: an activity
     * is strictly less than a coordinate, so a reader holding one is already entitled to the other.
     */
    val activity: com.cirava.app.domain.activity.ActivityKind? = null,
    val activityCertainty: com.cirava.app.domain.activity.ActivityCertainty? = null,
    /** When the activity was observed. Older than [capturedAt] when the last upload could not classify. */
    val activityAt: Instant? = null,
    /** Their phone's battery (0–100), whether charging, and when it said so (2026-11-29). Same grant as the position. */
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val batteryAt: Instant? = null
) {
    init {
        require(accuracyMeters == null || (accuracyMeters.isFinite() && accuracyMeters > 0f)) { "accuracy must be positive" }
        require(deviceSeq >= 0) { "deviceSeq cannot be negative" }
    }

    fun age(now: Instant): Duration = java.time.Duration.between(capturedAt, now).toKotlinDuration().coerceAtLeast(Duration.ZERO)

    fun freshness(now: Instant, policy: FreshnessPolicy = FreshnessPolicy.InitialDefaults): LocationFreshness = policy.classify(age(now))

    /** Monotonic acceptance: strictly newer by capture, or the same capture with a later sequence. */
    fun isNewerThan(other: RemoteLocation?): Boolean = other == null ||
        capturedAt.isAfter(other.capturedAt) ||
        (capturedAt == other.capturedAt && deviceSeq > other.deviceSeq)

    /** What the OS granted, as a reader understands it: precision on the wire is what the sharer allowed. */
    val accuracyMode: LocationAccuracyMode
        get() = when (precision) { LocationPrecision.Precise -> LocationAccuracyMode.Precise; LocationPrecision.Approximate -> LocationAccuracyMode.Approximate }
}

/**
 * Why a person's location cannot be shown, when it cannot. Distinct so the UI never
 * says "no location" for six different facts (docs/plans/phase-12-plan.md §102).
 */
enum class RemoteLocationUnavailableReason {
    /** The server refused: no effective grant, membership ended, circle gone. */
    NotAuthorized,
    /** The sharer revoked or their sharing expired since we last knew. */
    SharingEnded,
    /** The person has never published, or not since their sharing began. */
    NeverPublished,
    /** No route to Cirava; whatever is cached is last-known. */
    Offline,
    /** Cirava answered but could not serve. */
    ServerUnavailable,
    /** This device's session is no longer valid. */
    SessionEnded,
    RateLimited
}
