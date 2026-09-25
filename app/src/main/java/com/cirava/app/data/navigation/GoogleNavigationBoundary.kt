package com.cirava.app.data.navigation

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.cirava.app.data.map.ManifestMapConfiguration
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.navigation.GuidanceArrival
import com.cirava.app.domain.navigation.GuidanceAvailability
import com.cirava.app.domain.navigation.GuidanceFailure
import com.cirava.app.domain.navigation.GuidanceProgress
import com.cirava.app.domain.navigation.GuidanceState
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.NavigationBoundary
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.TrafficDelay
import com.cirava.app.domain.navigation.TravelMode
import com.google.android.libraries.navigation.ArrivalEvent
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.TimeAndDistance
import com.google.android.libraries.navigation.Waypoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.Clock
import java.time.Duration
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * The **only** file in the app that imports `com.google.android.libraries.navigation`
 * (docs/adr/0043). It drives the Navigation SDK's navigator and translates everything it
 * says into Cirava's own guidance vocabulary; no screen, ViewModel or domain type ever
 * sees a `Navigator`, a `Waypoint` or a `RouteStatus`.
 *
 * Three things this deliberately does **not** do:
 *
 * - It never accepts the provider's terms on the person's behalf. `areTermsAccepted` is
 *   read, and [GuidanceAvailability.TermsNotAccepted] is reported so a screen can ask;
 *   the dialog needs an Activity and belongs to the UI layer ([showTermsDialog]).
 * - It never starts guidance without location permission — it reports
 *   [GuidanceAvailability.LocationPermissionMissing] instead of letting the SDK fail
 *   opaquely.
 * - It never invents progress. Remaining time and distance come from the navigator's own
 *   `getCurrentTimeAndDistance()`, which is the one traffic-aware figure Cirava has and
 *   costs nothing extra; when the navigator has no figure, Cirava shows none.
 */
@Singleton
class GoogleNavigationBoundary @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val configuration: ManifestMapConfiguration,
    private val clock: Clock,
    private val scope: CoroutineScope
) : NavigationBoundary {

    private val state = MutableStateFlow(GuidanceStatus(GuidanceAvailability.NotConfigured))
    override val status: StateFlow<GuidanceStatus> = state.asStateFlow()

    private val arrivalEvents = MutableSharedFlow<GuidanceArrival>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val arrivals: Flow<GuidanceArrival> = arrivalEvents.asSharedFlow()

    @Volatile private var navigator: Navigator? = null
    @Volatile private var current: NavigationDestination? = null

    private val arrivalListener = Navigator.ArrivalListener { event: ArrivalEvent ->
        val destination = current ?: return@ArrivalListener
        state.value = state.value.copy(state = GuidanceState.Arrived)
        scope.launch { arrivalEvents.emit(GuidanceArrival(destination, event.isFinalDestination)) }
    }

    private val timeListener = Navigator.RemainingTimeOrDistanceChangedListener {
        val navigator = navigator ?: return@RemainingTimeOrDistanceChangedListener
        val reading = runCatching { navigator.currentTimeAndDistance }.getOrNull() ?: return@RemainingTimeOrDistanceChangedListener
        state.value = state.value.copy(progress = reading.toProgress())
    }

    override suspend fun refreshAvailability() {
        state.value = state.value.copy(availability = availability())
    }

    /** What the device can do right now, read rather than assumed. */
    private fun availability(): GuidanceAvailability = when {
        configuration.availability() != MapAvailability.Available -> GuidanceAvailability.NotConfigured
        !hasLocationPermission() -> GuidanceAvailability.LocationPermissionMissing
        !NavigationApi.areTermsAccepted(application()) -> GuidanceAvailability.TermsNotAccepted
        else -> GuidanceAvailability.Ready
    }

    override suspend fun start(destination: NavigationDestination, mode: TravelMode): GuidanceStatus {
        val available = availability()
        if (available != GuidanceAvailability.Ready) {
            return GuidanceStatus(available).also { state.value = it }
        }
        state.value = GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Preparing)

        val navigator = obtainNavigator()
        if (navigator == null) {
            // obtainNavigator already recorded the provider's reason.
            return state.value
        }

        current = destination
        val waypoint = runCatching {
            Waypoint.builder()
                .setLatLng(destination.coordinate.latitude, destination.coordinate.longitude)
                .setTitle(destination.label)
                .build()
        }.getOrNull()
        if (waypoint == null) {
            return GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Failed, failure = GuidanceFailure.DestinationRejected)
                .also { state.value = it }
        }

        val routing = RoutingOptions().travelMode(mode.toNavigationTravelMode())
        val status = awaitRouteStatus(navigator.setDestination(waypoint, routing))
        return when (status) {
            Navigator.RouteStatus.OK -> {
                navigator.addArrivalListener(arrivalListener)
                // Ask for an update every 10 s or 100 m — enough to keep an ETA honest,
                // far below anything that would churn the UI.
                navigator.addRemainingTimeOrDistanceChangedListener(10, 100, timeListener)
                navigator.startGuidance()
                GuidanceStatus(
                    availability = GuidanceAvailability.Ready,
                    state = GuidanceState.Guiding,
                    progress = runCatching { navigator.currentTimeAndDistance }.getOrNull()?.toProgress()
                ).also { state.value = it }
            }
            else -> GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Failed, failure = status.toFailure())
                .also { state.value = it }
        }
    }

    override suspend fun stop() {
        val navigator = navigator
        current = null
        if (navigator == null) {
            state.value = state.value.copy(state = GuidanceState.Idle, progress = null)
            return
        }
        runCatching {
            navigator.removeArrivalListener(arrivalListener)
            navigator.stopGuidance()
            navigator.clearDestinations()
        }
        state.value = state.value.copy(state = GuidanceState.Stopped, progress = null)
    }

    /** Fetches the navigator once and keeps it; the SDK's listener is bridged to a coroutine. */
    private suspend fun obtainNavigator(): Navigator? {
        navigator?.let { return it }
        val app = application()
        val obtained = suspendCancellableCoroutine { continuation ->
            NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
                override fun onNavigatorReady(ready: Navigator) {
                    if (continuation.isActive) continuation.resume(Result.success(ready))
                }

                override fun onError(errorCode: Int) {
                    if (continuation.isActive) continuation.resume(Result.failure(NavigatorUnavailable(errorCode)))
                }
            })
        }
        return obtained.fold(
            onSuccess = { it.also { navigator = it } },
            onFailure = { failure ->
                val code = (failure as? NavigatorUnavailable)?.code
                state.value = GuidanceStatus(availability = code.toAvailability(), state = GuidanceState.Failed)
                null
            }
        )
    }

    private class NavigatorUnavailable(val code: Int) : Exception()

    /** Bridges the SDK's future to a coroutine; a cancelled caller stops waiting, the SDK keeps its own state. */
    private suspend fun awaitRouteStatus(future: com.google.android.libraries.navigation.ListenableResultFuture<Navigator.RouteStatus>): Navigator.RouteStatus =
        suspendCancellableCoroutine { continuation ->
            future.setOnResultListener { result ->
                if (continuation.isActive) continuation.resume(result)
            }
        }

    private fun application(): Application = context.applicationContext as Application

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun TimeAndDistance.toProgress() = GuidanceProgress(
        remaining = Duration.ofSeconds(seconds.toLong().coerceAtLeast(0)),
        metresRemaining = meters.coerceAtLeast(0),
        delay = delaySeverity.toDelay(),
        reportedAt = clock.instant()
    )

    companion object {
        /** The provider's route status as one of Cirava's named failures. Nothing is passed through raw. */
        fun Navigator.RouteStatus.toFailure(): GuidanceFailure = when (this) {
            Navigator.RouteStatus.NO_ROUTE_FOUND -> GuidanceFailure.NoRouteFound
            Navigator.RouteStatus.NETWORK_ERROR -> GuidanceFailure.NetworkError
            Navigator.RouteStatus.QUOTA_CHECK_FAILED -> GuidanceFailure.QuotaExceeded
            Navigator.RouteStatus.ROUTE_CANCELED -> GuidanceFailure.Cancelled
            Navigator.RouteStatus.LOCATION_DISABLED -> GuidanceFailure.LocationDisabled
            Navigator.RouteStatus.LOCATION_UNKNOWN -> GuidanceFailure.LocationUnknown
            Navigator.RouteStatus.WAYPOINT_ERROR, Navigator.RouteStatus.DUPLICATE_WAYPOINTS_ERROR -> GuidanceFailure.DestinationRejected
            else -> GuidanceFailure.Unknown
        }

        /** The SDK's set-up error as the one fact the person is entitled to. */
        fun Int?.toAvailability(): GuidanceAvailability = when (this) {
            NavigationApi.ErrorCode.NOT_AUTHORIZED -> GuidanceAvailability.NotAuthorized
            NavigationApi.ErrorCode.TERMS_NOT_ACCEPTED -> GuidanceAvailability.TermsNotAccepted
            NavigationApi.ErrorCode.LOCATION_PERMISSION_MISSING -> GuidanceAvailability.LocationPermissionMissing
            NavigationApi.ErrorCode.NETWORK_ERROR -> GuidanceAvailability.NetworkError
            else -> GuidanceAvailability.NotConfigured
        }

        fun Int.toDelay(): TrafficDelay = when (this) {
            TimeAndDistance.DELAY_LIGHT -> TrafficDelay.Light
            TimeAndDistance.DELAY_MEDIUM -> TrafficDelay.Medium
            TimeAndDistance.DELAY_HEAVY -> TrafficDelay.Heavy
            else -> TrafficDelay.Unknown
        }

        fun TravelMode.toNavigationTravelMode(): Int = when (this) {
            TravelMode.Drive -> RoutingOptions.TravelMode.DRIVING
            TravelMode.Walk -> RoutingOptions.TravelMode.WALKING
            TravelMode.Cycle -> RoutingOptions.TravelMode.CYCLING
        }

        /**
         * Shows the provider's terms. It needs an Activity, so the UI calls this — the
         * boundary never decides for the person, and `onResult` tells the caller what they chose.
         */
        fun showTermsDialog(activity: Activity, companyName: String, onResult: (Boolean) -> Unit) {
            NavigationApi.showTermsAndConditionsDialog(activity, companyName) { accepted -> onResult(accepted) }
        }
    }
}
