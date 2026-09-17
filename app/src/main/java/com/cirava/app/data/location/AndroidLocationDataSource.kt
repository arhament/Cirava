package com.cirava.app.data.location

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingQuality
import com.cirava.app.domain.location.TimestampPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The platform boundary. The only class in the app that touches
 * `android.location`, chosen over Play Services' fused client deliberately
 * (docs/adr/0009): no dependency, no GMS requirement, and an honest provider name
 * per fix.
 *
 * Every platform call is guarded by a permission read *and* a `SecurityException`
 * catch that reports [LocationEvent.PermissionLost], because the grant can be
 * withdrawn between the check and the call. Nothing here logs a location.
 *
 * Provider choice by API level:
 * - **31+**: the platform fused provider with a [LocationRequest] built from the plan.
 *   Hardware-verified on Android 15.
 * - **28–30**: no platform fused provider. Precise → GPS and NETWORK; approximate →
 *   NETWORK only. Compiled and unit-tested; **not verified on hardware** (TESTING.md).
 *
 * On Android 12+ an app holding only approximate permission receives fixes coarsened
 * by the platform and throttled to a low cadence. That is reported as it is.
 */
@Singleton
class AndroidLocationDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val clock: Clock,
    private val timestamps: TimestampPolicy
) : LocationDataSource {

    private val manager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val activityManager: ActivityManager = context.getSystemService(ActivityManager::class.java)
    private val powerManager: PowerManager = context.getSystemService(PowerManager::class.java)

    /** Registered platform listeners right now. Tests assert this returns to zero. */
    @VisibleForTesting
    val activeListeners = AtomicInteger(0)

    override fun systemStatus(): LocationSystemStatus = LocationSystemStatus(
        permission = when {
            granted(Manifest.permission.ACCESS_FINE_LOCATION) -> LocationPermissionStatus.Precise
            granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> LocationPermissionStatus.Approximate
            else -> LocationPermissionStatus.NotGranted
        },
        servicesEnabled = manager.isLocationEnabled,
        backgroundRestricted = activityManager.isBackgroundRestricted,
        powerSaveMode = powerManager.isPowerSaveMode
    )

    override suspend fun lastKnown(): LocationSample? {
        val permission = systemStatus().permission
        if (permission == LocationPermissionStatus.NotGranted) return null
        return try {
            providersFor(permission)
                .mapNotNull { provider -> manager.getLastKnownLocation(provider) }
                .maxByOrNull { it.elapsedRealtimeNanos }
                ?.let { toSample(it, permission.accuracyMode) }
        } catch (_: SecurityException) {
            null
        }
    }

    override fun updates(plan: SamplingPlan): Flow<LocationEvent> = callbackFlow {
        val permission = systemStatus().permission
        if (permission == LocationPermissionStatus.NotGranted) {
            trySend(LocationEvent.PermissionLost)
            close()
            return@callbackFlow
        }
        val mode = permission.accuracyMode
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                toSample(location, mode)?.let { trySend(LocationEvent.Sample(it)) }
            }

            override fun onLocationChanged(locations: List<Location>) {
                locations.forEach(::onLocationChanged)
            }

            override fun onProviderDisabled(provider: String) {
                trySend(LocationEvent.ProviderUnavailable)
            }

            override fun onProviderEnabled(provider: String) {
                trySend(LocationEvent.ProviderRestored)
            }
        }

        val providers = providersFor(permission)
        var registered = false
        try {
            if (providers.isEmpty()) {
                trySend(LocationEvent.ProviderUnavailable)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val request = LocationRequest.Builder(plan.interval.inWholeMilliseconds)
                    .setQuality(quality(plan.quality))
                    .setMinUpdateIntervalMillis(plan.minInterval.inWholeMilliseconds)
                    .setMaxUpdateDelayMillis(plan.maxDelay.inWholeMilliseconds)
                    .build()
                providers.forEach { provider ->
                    manager.requestLocationUpdates(provider, request, ContextCompat.getMainExecutor(context), listener)
                }
                registered = true
            } else {
                @Suppress("DEPRECATION")
                providers.forEach { provider ->
                    manager.requestLocationUpdates(provider, plan.interval.inWholeMilliseconds, 0f, listener, Looper.getMainLooper())
                }
                registered = true
            }
        } catch (_: SecurityException) {
            // A provider registered before the one that threw must not outlive the flow: removeUpdates is a no-op otherwise.
            runCatching { manager.removeUpdates(listener) }
            trySend(LocationEvent.PermissionLost)
            close()
        } catch (e: IllegalArgumentException) {
            // The provider does not exist on this device. Reported, never guessed around.
            runCatching { manager.removeUpdates(listener) }
            trySend(LocationEvent.Failure(e.javaClass.simpleName))
            close()
        }
        if (registered) {
            activeListeners.incrementAndGet()
            if (providers.none { manager.isProviderEnabled(it) }) trySend(LocationEvent.ProviderUnavailable)
        }

        awaitClose {
            if (registered) {
                manager.removeUpdates(listener)
                activeListeners.decrementAndGet()
            }
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Which providers to ask, given what we may receive. Only providers the device
     * actually has are returned, so a missing provider is an honest empty list rather
     * than an exception.
     */
    private fun providersFor(permission: LocationPermissionStatus): List<String> {
        val wanted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(LocationManager.FUSED_PROVIDER)
        } else when (permission) {
            LocationPermissionStatus.Precise -> listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            LocationPermissionStatus.Approximate -> listOf(LocationManager.NETWORK_PROVIDER)
            LocationPermissionStatus.NotGranted -> emptyList()
        }
        return wanted.filter { hasProvider(it) }
    }

    private fun hasProvider(name: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) manager.hasProvider(name)
        else manager.allProviders.contains(name)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun quality(quality: SamplingQuality): Int = when (quality) {
        SamplingQuality.HighAccuracy -> LocationRequest.QUALITY_HIGH_ACCURACY
        SamplingQuality.BalancedPower -> LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
        SamplingQuality.LowPower -> LocationRequest.QUALITY_LOW_POWER
    }

    /**
     * Platform → domain. Returns `null` for anything the domain refuses (a coordinate
     * out of range, a fix from the future) rather than repairing it.
     */
    private fun toSample(location: Location, mode: LocationAccuracyMode): LocationSample? {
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

    private fun sourceOf(provider: String?): LocationSource = when (provider) {
        LocationManager.GPS_PROVIDER -> LocationSource.Gnss
        LocationManager.NETWORK_PROVIDER -> LocationSource.Network
        LocationManager.PASSIVE_PROVIDER -> LocationSource.Passive
        // "fused" and anything else: the platform does not say where it came from, so neither do we.
        else -> LocationSource.Unknown
    }
}
