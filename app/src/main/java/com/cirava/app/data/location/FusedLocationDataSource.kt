package com.cirava.app.data.location

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationDataSource
import com.cirava.app.domain.location.LocationEvent
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.SamplingPlan
import com.cirava.app.domain.location.SamplingQuality
import com.cirava.app.domain.location.TimestampPolicy
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Google Play's fused location provider behind the same boundary as the platform one
 * (docs/adr/0037). Chosen by [LocationProviderSelector] only when Play services are
 * usable on the device; nothing above the boundary knows which client produced a
 * sample, and the sample says `Unknown` for its source because the fused client does
 * not name one. Same guards as the platform source: a permission read before every
 * call and `SecurityException` reported as [LocationEvent.PermissionLost].
 */
@Singleton
class FusedLocationDataSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
    clock: Clock,
    timestamps: TimestampPolicy
) : LocationDataSource {

    private val mapping = LocationMapping(clock, timestamps)
    private val client: FusedLocationProviderClient by lazy { LocationServices.getFusedLocationProviderClient(context) }
    private val manager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val activityManager: ActivityManager = context.getSystemService(ActivityManager::class.java)
    private val powerManager: PowerManager = context.getSystemService(PowerManager::class.java)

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
        return withContext(Dispatchers.IO) {
            try {
                Tasks.await(client.lastLocation)?.let { mapping.toSample(it, permission.accuracyMode) }
            } catch (_: SecurityException) { null } catch (_: Exception) { null }
        }
    }

    override fun updates(plan: SamplingPlan): Flow<LocationEvent> = callbackFlow {
        val permission = systemStatus().permission
        if (permission == LocationPermissionStatus.NotGranted) {
            trySend(LocationEvent.PermissionLost); close(); return@callbackFlow
        }
        val mode: LocationAccuracyMode = permission.accuracyMode
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.forEach { location -> mapping.toSample(location, mode)?.let { trySend(LocationEvent.Sample(it)) } }
            }
            override fun onLocationAvailability(availability: LocationAvailability) {
                trySend(if (availability.isLocationAvailable) LocationEvent.ProviderRestored else LocationEvent.ProviderUnavailable)
            }
        }
        val request = LocationRequest.Builder(priority(plan.quality, permission), plan.interval.inWholeMilliseconds)
            .setMinUpdateIntervalMillis(plan.minInterval.inWholeMilliseconds)
            .setMaxUpdateDelayMillis(plan.maxDelay.inWholeMilliseconds)
            .setMinUpdateDistanceMeters(plan.minDisplacementMeters)
            .setWaitForAccurateLocation(false)
            .build()
        var registered = false
        try {
            client.requestLocationUpdates(request, callback, Looper.getMainLooper())
            registered = true
            activeListeners.incrementAndGet()
        } catch (_: SecurityException) {
            trySend(LocationEvent.PermissionLost); close()
        } catch (e: Exception) {
            trySend(LocationEvent.Failure(e.javaClass.simpleName)); close()
        }
        awaitClose {
            if (registered) {
                runCatching { client.removeLocationUpdates(callback) }
                activeListeners.decrementAndGet()
            }
        }
    }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Approximate permission never asks for more than the OS will give: high accuracy would be refused anyway. */
    private fun priority(quality: SamplingQuality, permission: LocationPermissionStatus): Int = when {
        permission == LocationPermissionStatus.Approximate -> Priority.PRIORITY_LOW_POWER
        quality == SamplingQuality.HighAccuracy -> Priority.PRIORITY_HIGH_ACCURACY
        quality == SamplingQuality.BalancedPower -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
        else -> Priority.PRIORITY_LOW_POWER
    }

    companion object {
        /** Whether Play services can serve location here, read once per call: it changes with updates and OEM decisions. */
        fun playServicesUsable(context: Context): Boolean =
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }
}

/** Which provider is in use, for the status line and the benchmark; never for the domain. */
enum class LocationProviderKind { Fused, Platform }

/**
 * The one [LocationDataSource] the engine is given (docs/adr/0037): the fused client
 * when Play services are usable, the platform client otherwise, decided at each
 * registration so a device that gains or loses Play services is followed without a
 * restart. A forced choice exists for the benchmark and the device tests only.
 */
@Singleton
class LocationProviderSelector @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val fused: FusedLocationDataSource,
    private val platform: AndroidLocationDataSource
) : LocationDataSource {
    @Volatile var forced: LocationProviderKind? = null

    fun current(): LocationProviderKind = forced ?: if (FusedLocationDataSource.playServicesUsable(context)) LocationProviderKind.Fused else LocationProviderKind.Platform

    private fun active(): LocationDataSource = when (current()) { LocationProviderKind.Fused -> fused; LocationProviderKind.Platform -> platform }

    override fun systemStatus(): LocationSystemStatus = active().systemStatus()
    override suspend fun lastKnown(): LocationSample? = active().lastKnown()
    override fun updates(plan: SamplingPlan): Flow<LocationEvent> = active().updates(plan)
}
