package com.cirava.app.features.navigation

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripSnapshot
import kotlinx.coroutines.flow.StateFlow

/** What the trip surface renders: the trip itself, and whether guidance can be offered. */
data class TripUi(
    val snapshot: TripSnapshot,
    val guidance: GuidanceStatus,
    /** False on a build with no backend: route planning is impossible and the screen says so. */
    val routingAvailable: Boolean,
    val message: String? = null
)

/**
 * What the trip and navigation surfaces need from whoever drives them. `TripViewModel`
 * is the production implementation over `TripController` and the navigation boundary;
 * screens depend only on this.
 */
interface TripHost {
    val state: StateFlow<TripUi>

    /** Plans a route to a destination. Nothing starts and nothing is shared until [start]. */
    fun plan(destination: NavigationDestination, mode: TravelMode = TravelMode.Drive)

    /** Switches to an alternative that was already returned. Buys nothing. */
    fun choose(routeId: RouteId)

    /** Begins the journey: collection starts here, by this action. */
    fun start()

    /** Hands the trip to turn-by-turn guidance. Refused honestly when the provider is not ready. */
    fun startGuidance()
    fun stopGuidance()

    /** Ends the journey before arriving. */
    fun cancel()

    /** Clears a finished trip from the surface. */
    fun clear()

    fun clearMessage()

    /** The route as drawn on the map; empty when there is nothing to draw. */
    val routeShape: List<Coordinate>
}
