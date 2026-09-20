package com.cirava.app.domain.location.cloud

import java.time.Duration
import java.time.Instant

/**
 * What a published point must satisfy to be believed (docs/adr/0038 §18–19, §32).
 * Shared so the phone never sends what the server will refuse and the server never
 * accepts what the phone would not. The server applies these against its own clock;
 * the phone applies them against its own before sending. A device with a wrong clock
 * gets its points rejected with a reason it can act on — it is not silently "fixed".
 */
object LocationPublicationRules {
    /** How far ahead of the receiver's clock a capture may claim to be. Covers honest skew, not a wrong year. */
    val maxFutureSkew: Duration = Duration.ofSeconds(60)

    /** Older than this is history the viewer never asked for; it is refused, not backfilled. */
    val maxAge: Duration = Duration.ofHours(24)

    const val MAX_ACCURACY_METERS = 10_000f
    const val MAX_SPEED_MPS = 150f
    const val MAX_POINTS_PER_PUBLISH = 20

    enum class Rejection { FutureCapture, TooOld, AccuracyOutOfRange, SpeedOutOfRange, BearingOutOfRange, CoordinateOutOfRange, SequenceReplayed, SequenceNotIncreasing }

    /** `null` when acceptable. Coordinates are range-checked by [com.cirava.app.domain.location.Coordinate] before this is reached. */
    fun validate(capturedAt: Instant, accuracyMeters: Float?, speedMps: Float?, bearingDegrees: Float?, now: Instant): Rejection? = when {
        capturedAt.isAfter(now.plus(maxFutureSkew)) -> Rejection.FutureCapture
        capturedAt.isBefore(now.minus(maxAge)) -> Rejection.TooOld
        accuracyMeters != null && !(accuracyMeters.isFinite() && accuracyMeters > 0f && accuracyMeters <= MAX_ACCURACY_METERS) -> Rejection.AccuracyOutOfRange
        speedMps != null && !(speedMps.isFinite() && speedMps >= 0f && speedMps <= MAX_SPEED_MPS) -> Rejection.SpeedOutOfRange
        bearingDegrees != null && !(bearingDegrees.isFinite() && bearingDegrees >= 0f && bearingDegrees < 360f) -> Rejection.BearingOutOfRange
        else -> null
    }
}
