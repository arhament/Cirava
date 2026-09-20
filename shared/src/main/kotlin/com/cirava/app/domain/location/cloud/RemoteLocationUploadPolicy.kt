package com.cirava.app.domain.location.cloud

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSample
import java.time.Instant
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/** Great-circle distance in metres (haversine, mean Earth radius). Enough for "did they move". */
fun Coordinate.distanceMetersTo(other: Coordinate): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(other.latitude - latitude)
    val dLon = Math.toRadians(other.longitude - longitude)
    val a = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(latitude)) * cos(Math.toRadians(other.latitude)) * sin(dLon / 2) * sin(dLon / 2)
    return 2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
}

/** How the person is moving, as far as the fixes can tell; decides how often a viewer needs news. */
enum class MovementClass { Stationary, Walking, Driving }

object MovementClassifier {
    /** Speed first when the platform gives one; otherwise displacement over time against the last published point. */
    fun classify(sample: LocationSample, lastPublished: PublishedPoint?, walkingFromMps: Float = 0.5f, drivingFromMps: Float = 6f): MovementClass {
        val speed = sample.speedMps ?: lastPublished?.let { last ->
            val seconds = java.time.Duration.between(last.capturedAt, sample.capturedAt).seconds
            if (seconds <= 0) null else (sample.coordinate.distanceMetersTo(last.coordinate) / seconds).toFloat()
        }
        return when {
            speed == null -> MovementClass.Stationary
            speed >= drivingFromMps -> MovementClass.Driving
            speed >= walkingFromMps -> MovementClass.Walking
            else -> MovementClass.Stationary
        }
    }
}

/** The last point this device had accepted by the server: what a viewer already knows. */
data class PublishedPoint(val coordinate: Coordinate, val capturedAt: Instant, val accuracyMeters: Float?)

enum class BatteryBand { Unknown, Normal, Low, Critical }

/** Everything about the device's situation the policy may read. Coarse by design. */
data class UploadSituation(
    val sharingPrecision: LocationPrecision,
    val powerSaveMode: Boolean,
    val battery: BatteryBand,
    val safetyActive: Boolean,
    val drivingActive: Boolean,
    val foreground: Boolean,
    val networkAvailable: Boolean
)

sealed interface UploadDecision {
    data class Publish(val movement: MovementClass) : UploadDecision
    data class Skip(val reason: SkipReason, val movement: MovementClass) : UploadDecision
}

enum class SkipReason {
    /** Not enough time since the last accepted point for this movement class. */
    TooSoon,
    /** Moved less than the class's threshold, and the last point is not yet stale. */
    NotMaterial,
    /** The fix is too inaccurate to improve on what the viewer has. */
    PoorAccuracy,
    /** Nothing can be sent; the service keeps the best point for when the network returns. */
    Offline,
    /** Same or older capture than what was already published. */
    NotNewer
}

/**
 * Decides whether a fix is worth a viewer's attention (docs/adr/0041). Not every GPS
 * point is; a stationary phone reporting every five seconds is battery, bandwidth and
 * storage spent on telling people nothing. Time and distance are read together, per
 * movement class, and a fix that would be skipped is still sent once the last point is
 * older than [maxStaleness], so a viewer's "updated X ago" never drifts unbounded
 * while the person is sharing.
 *
 * ## INITIAL DEFAULTS, unvalidated — like every policy in this repository. The
 * device benchmark and `LocationTelemetry` are what change these numbers.
 */
data class RemoteLocationUploadPolicy(
    val stationary: Cadence = Cadence(minInterval = 5.minutes, minDistanceMeters = 50.0),
    val walking: Cadence = Cadence(minInterval = 30.seconds, minDistanceMeters = 25.0),
    val driving: Cadence = Cadence(minInterval = 10.seconds, minDistanceMeters = 100.0),
    /** A safety session or an active drive: whoever is watching wants the next point. */
    val responsive: Cadence = Cadence(minInterval = 10.seconds, minDistanceMeters = 0.0),
    /** Approximate sharing has nothing to gain from a fast cadence: the platform already coarsens the fix. */
    val approximateMinInterval: Duration = 2.minutes,
    val powerSaveStretch: Int = 2,
    val lowBatteryStretch: Int = 2,
    val criticalBatteryStretch: Int = 3,
    /** Worse than this is not sent while a better recent point exists. */
    val maxAcceptedAccuracyMeters: Float = 200f,
    /** Past this age the next acceptable fix is sent whatever the cadence says. */
    val maxStaleness: Duration = 10.minutes
) {
    data class Cadence(val minInterval: Duration, val minDistanceMeters: Double) {
        init { require(minInterval >= Duration.ZERO && minDistanceMeters >= 0) }
    }

    init { require(powerSaveStretch >= 1 && lowBatteryStretch >= 1 && criticalBatteryStretch >= 1) }

    fun decide(sample: LocationSample, lastPublished: PublishedPoint?, situation: UploadSituation, now: Instant): UploadDecision {
        val movement = MovementClassifier.classify(sample, lastPublished)
        if (lastPublished != null && !sample.capturedAt.isAfter(lastPublished.capturedAt)) return UploadDecision.Skip(SkipReason.NotNewer, movement)
        if (!situation.networkAvailable) return UploadDecision.Skip(SkipReason.Offline, movement)
        if (lastPublished == null) {
            // The first point a viewer will ever see: sent unless it is worthless.
            return if (sample.accuracyMeters != null && sample.accuracyMeters > maxAcceptedAccuracyMeters * 5) UploadDecision.Skip(SkipReason.PoorAccuracy, movement) else UploadDecision.Publish(movement)
        }
        val sinceLast = java.time.Duration.between(lastPublished.capturedAt, sample.capturedAt).toKotlinDuration()
        val stale = sinceLast >= maxStaleness
        val poor = sample.accuracyMeters != null && sample.accuracyMeters > maxAcceptedAccuracyMeters
        if (poor && !stale) return UploadDecision.Skip(SkipReason.PoorAccuracy, movement)
        if (stale) return UploadDecision.Publish(movement)

        val cadence = cadenceFor(movement, situation)
        if (sinceLast < cadence.minInterval) return UploadDecision.Skip(SkipReason.TooSoon, movement)
        val moved = sample.coordinate.distanceMetersTo(lastPublished.coordinate)
        if (moved < cadence.minDistanceMeters) return UploadDecision.Skip(SkipReason.NotMaterial, movement)
        return UploadDecision.Publish(movement)
    }

    fun cadenceFor(movement: MovementClass, situation: UploadSituation): Cadence {
        val base = when {
            situation.safetyActive || situation.drivingActive -> responsive
            movement == MovementClass.Driving -> driving
            movement == MovementClass.Walking -> walking
            else -> stationary
        }
        if (situation.safetyActive) return base // safety is never slowed by power policy
        var interval = base.minInterval
        if (situation.sharingPrecision == LocationPrecision.Approximate && interval < approximateMinInterval) interval = approximateMinInterval
        if (situation.powerSaveMode) interval *= powerSaveStretch
        when (situation.battery) {
            BatteryBand.Low -> interval *= lowBatteryStretch
            BatteryBand.Critical -> interval *= criticalBatteryStretch
            else -> Unit
        }
        return base.copy(minInterval = interval)
    }

    /**
     * Coalescing: of two fixes waiting to go, which one is worth sending. The newer wins
     * unless it is much less accurate than a point captured moments before it.
     */
    fun betterOf(a: LocationSample, b: LocationSample): LocationSample {
        val (older, newer) = if (a.capturedAt.isAfter(b.capturedAt)) b to a else a to b
        val close = java.time.Duration.between(older.capturedAt, newer.capturedAt).seconds <= 30
        val newerMuchWorse = older.accuracyMeters != null && newer.accuracyMeters != null && newer.accuracyMeters > older.accuracyMeters * 2
        return if (close && newerMuchWorse) older else newer
    }

    companion object {
        val InitialDefaults = RemoteLocationUploadPolicy()
    }
}
