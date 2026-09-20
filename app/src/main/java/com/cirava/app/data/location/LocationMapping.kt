package com.cirava.app.data.location

import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.TimestampPolicy
import java.time.Clock
import java.time.Instant

/**
 * Platform → domain, shared by every provider so a fix means the same thing whichever
 * client produced it (docs/adr/0037). Returns `null` for anything the domain refuses
 * (a coordinate out of range, a fix from the future) rather than repairing it.
 */
class LocationMapping(private val clock: Clock, private val timestamps: TimestampPolicy) {

    fun toSample(location: Location, mode: LocationAccuracyMode): LocationSample? {
        val receivedAt = clock.instant()
        val elapsedSinceCapture = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        val resolved = timestamps.resolve(receivedAt, elapsedSinceCapture, Instant.ofEpochMilli(location.time)) ?: return null
        val coordinate = runCatching { Coordinate(location.latitude, location.longitude) }.getOrNull() ?: return null
        val mocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) location.isMock else @Suppress("DEPRECATION") location.isFromMockProvider
        return runCatching {
            LocationSample(
                coordinate = coordinate,
                capturedAt = resolved.capturedAt,
                receivedAt = receivedAt,
                accuracyMeters = if (location.hasAccuracy() && location.accuracy > 0f) location.accuracy else null,
                altitudeMeters = if (location.hasAltitude()) location.altitude else null,
                speedMps = if (location.hasSpeed()) location.speed else null,
                bearingDegrees = if (location.hasBearing()) location.bearing else null,
                source = sourceOf(location.provider),
                accuracyMode = mode,
                mocked = mocked,
                clockSkewSuspected = resolved.clockSkewSuspected
            )
        }.getOrNull()
    }

    fun sourceOf(provider: String?): LocationSource = when (provider) {
        LocationManager.GPS_PROVIDER -> LocationSource.Gnss
        LocationManager.NETWORK_PROVIDER -> LocationSource.Network
        LocationManager.PASSIVE_PROVIDER -> LocationSource.Passive
        // "fused" and anything else: the platform does not say where it came from, so neither do we.
        else -> LocationSource.Unknown
    }
}
