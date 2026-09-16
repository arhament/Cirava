package com.cirava.app.domain.location

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toKotlinDuration

/**
 * A point on the Earth. Ranges are enforced at construction so an invalid position can
 * never exist in the domain; a provider bug becomes a rejected sample, not a dot in
 * the Arctic.
 *
 * `toString` is redacted: a coordinate is precise personal data and must never reach a
 * log through an accidental string conversion (SECURITY.md).
 */
data class Coordinate(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "latitude out of range" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "longitude out of range" }
    }

    override fun toString(): String = "Coordinate(***)"
}

/**
 * Where a sample came from, as far as Android will truthfully tell us.
 *
 * [Unknown] is a legitimate answer, not a failure: the platform's fused provider
 * reports the provider name "fused" and nothing about the physical origin. Cirava says
 * "unknown" rather than guessing "GPS" because a guess presented as a fact is exactly
 * what the truth model exists to prevent.
 */
enum class LocationSource {
    Gnss,
    Network,
    Passive,
    GeofenceTransition,
    ManualCheckIn,
    Unknown
}

/**
 * What the OS is *allowing* this app to receive. Derived from the actual permission
 * grant, never from the accuracy number: on Android 12+ a person can grant approximate
 * location only, and every sample then carries that fact.
 *
 * Distinct from [LocationPrecision], which is what a person *chooses to share*. A
 * device can have precise permission while its owner shares only approximately.
 */
enum class LocationAccuracyMode {
    Precise,
    Approximate,
    Unknown
}

/**
 * One positional reading and everything needed to tell the truth about it.
 *
 * [capturedAt] is when the device produced the fix; [receivedAt] is when Cirava got it.
 * They differ — a fix can sit in a provider queue or a batch — and age is always
 * measured from capture. A sample that claims to have been captured after it was
 * received is impossible and is rejected.
 *
 * Every optional field is `null` when Android did not supply it. An accuracy radius is
 * never invented, because a radius drawn on a map is a promise.
 *
 * [mocked] carries the platform's own mock-provider flag so a test location can never
 * be presented as real. [clockSkewSuspected] is set by [TimestampPolicy] when the
 * device's wall clock and its monotonic clock disagree about this fix.
 */
data class LocationSample(
    val coordinate: Coordinate,
    val capturedAt: Instant,
    val receivedAt: Instant,
    val accuracyMeters: Float?,
    val altitudeMeters: Double?,
    val speedMps: Float?,
    val bearingDegrees: Float?,
    val source: LocationSource,
    val accuracyMode: LocationAccuracyMode,
    val mocked: Boolean = false,
    val clockSkewSuspected: Boolean = false
) {
    init {
        require(!capturedAt.isAfter(receivedAt)) { "capturedAt cannot be after receivedAt" }
        require(accuracyMeters == null || (accuracyMeters.isFinite() && accuracyMeters > 0f)) { "accuracy must be positive" }
        require(altitudeMeters == null || altitudeMeters.isFinite()) { "altitude must be finite" }
        require(speedMps == null || (speedMps.isFinite() && speedMps >= 0f)) { "speed must be non-negative" }
        require(bearingDegrees == null || (bearingDegrees.isFinite() && bearingDegrees >= 0f && bearingDegrees < 360f)) {
            "bearing must be in [0, 360)"
        }
    }

    /** How long the fix took to reach Cirava. Telemetry input; never shown as freshness. */
    val transitLatency: Duration
        get() = java.time.Duration.between(capturedAt, receivedAt).toKotlinDuration()

    /** Age measured from capture. Never negative: a clock that runs backwards yields zero, not a future fix. */
    fun age(now: Instant): Duration =
        java.time.Duration.between(capturedAt, now).toKotlinDuration().coerceAtLeast(Duration.ZERO)
}

/**
 * Resolves a sample's timestamps from the two clocks Android provides, without
 * trusting either one alone.
 *
 * The monotonic (elapsed-realtime) delta between "now" and the fix is immune to the
 * wall clock being set, so [resolve] derives `capturedAt` from it. The provider's own
 * wall-clock stamp is then compared against that derivation: if they disagree by more
 * than [skewTolerance], the sample is flagged rather than either value being believed.
 *
 * A negative elapsed delta means the fix claims to come from the future. No timestamp
 * is manufactured for it — the sample is rejected (`null`).
 */
data class TimestampPolicy(val skewTolerance: Duration = 60_000.milliseconds) {

    data class Resolved(val capturedAt: Instant, val clockSkewSuspected: Boolean)

    fun resolve(receivedAt: Instant, elapsedSinceCaptureNanos: Long, reportedCapturedAt: Instant?): Resolved? {
        if (elapsedSinceCaptureNanos < 0) return null
        val capturedAt = receivedAt.minusNanos(elapsedSinceCaptureNanos)
        val skew = reportedCapturedAt?.let {
            java.time.Duration.between(it, capturedAt).abs().toKotlinDuration() > skewTolerance
        } ?: false
        return Resolved(capturedAt, skew)
    }

    companion object {
        val InitialDefaults = TimestampPolicy()
    }
}

/**
 * How precise a fix is *allowed* to be when shared, which is not the same as how
 * accurate it is or what the OS granted (see [LocationAccuracyMode]).
 *
 * [Approximate] is a legitimate, user-chosen state (zone-level sharing), not a
 * degradation. Presenting a deliberate choice as a fault would misrepresent the person
 * who made it.
 */
enum class LocationPrecision {
    Precise,
    Approximate
}
