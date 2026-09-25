package com.cirava.app.domain.navigation

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** The navigator reported arrival at a destination. */
data class GuidanceArrival(val destination: NavigationDestination, val isFinal: Boolean)

/**
 * Active turn-by-turn guidance, as Cirava's domain sees it. One implementation wraps the
 * Navigation SDK (`data/navigation/GoogleNavigationBoundary`); nothing else in the app
 * holds a navigator, a waypoint or any provider type (docs/adr/0043).
 *
 * Guidance is *not* the trip. A trip owns the destination, the lifecycle and the sharing;
 * this only drives the guidance engine and reports what it says.
 */
interface NavigationBoundary {
    val status: StateFlow<GuidanceStatus>

    /** Arrivals as the navigator reports them. The trip decides what an arrival means. */
    val arrivals: Flow<GuidanceArrival>

    /**
     * Re-reads whether guidance is possible (terms accepted, entitlement, permission).
     * Cheap and safe to call when a screen appears.
     */
    suspend fun refreshAvailability()

    /**
     * Hands a destination to the navigator and starts guidance. Returns the status it
     * settled on, so a caller can tell the person what happened without watching a flow.
     */
    suspend fun start(destination: NavigationDestination, mode: TravelMode): GuidanceStatus

    /** Stops guidance and clears the destination. Idempotent. */
    suspend fun stop()
}

/**
 * The binding for a build with no navigation provider: it reports [GuidanceAvailability.NotConfigured]
 * and starts nothing. A screen reading this shows "navigation isn't available on this
 * build" — never a fake guidance view.
 */
object UnavailableNavigationBoundary : NavigationBoundary {
    private val notConfigured = GuidanceStatus(GuidanceAvailability.NotConfigured)
    override val status: StateFlow<GuidanceStatus> = kotlinx.coroutines.flow.MutableStateFlow(notConfigured)
    override val arrivals: Flow<GuidanceArrival> = flowOf()
    override suspend fun refreshAvailability() = Unit
    override suspend fun start(destination: NavigationDestination, mode: TravelMode): GuidanceStatus = notConfigured
    override suspend fun stop() = Unit
}
