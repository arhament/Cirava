package com.cirava.app.features.navigation

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripSnapshot
import kotlinx.coroutines.flow.StateFlow

/** One circle the person could share this trip with, and whether they have. */
data class TripAudienceOption(val circleId: CircleId, val name: String, val selected: Boolean)

/** What the trip surface renders: the trip itself, and whether guidance can be offered. */
data class TripUi(
    val snapshot: TripSnapshot,
    val guidance: GuidanceStatus,
    /** False on a build with no backend: route planning is impossible and the screen says so. */
    val routingAvailable: Boolean,
    val message: String? = null,
    /**
     * The circles this trip could be shared with. Nothing is selected by default: a person
     * who says nothing has shared nothing (docs/adr/0043).
     */
    val audience: List<TripAudienceOption> = emptyList(),
    /** True once the trip is actually being shared, so the surface can say so plainly. */
    val sharing: Boolean = false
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

    /**
     * Chooses, or unchooses, one circle as this trip's audience. Before the trip starts this only
     * records the choice; afterwards it shares with, or withdraws from, that circle at once.
     */
    fun toggleAudience(circleId: CircleId)

    /** Clears a finished trip from the surface. */
    fun clear()

    fun clearMessage()

    /** The route as drawn on the map; empty when there is nothing to draw. */
    val routeShape: List<Coordinate>
}
