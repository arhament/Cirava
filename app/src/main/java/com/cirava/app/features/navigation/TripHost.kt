package com.cirava.app.features.navigation

import com.cirava.app.core.text.UiText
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
    val message: UiText? = null,
    /**
     * The circles this trip could be shared with. Nothing is selected by default: a person
     * who says nothing has shared nothing (docs/adr/0043).
     */
    val audience: List<TripAudienceOption> = emptyList(),
    /** True once the trip is actually being shared, so the surface can say so plainly. */
    val sharing: Boolean = false,
    /** "Check on me if I don't arrive" for this trip (Phase 18). */
    val watch: TripWatchState = TripWatchState.NotOffered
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

    /** Starts a check-in that ends when this trip arrives, told to the first circle it is shared with. */
    fun watchArrival()

    /** Clears a finished trip from the surface. */
    fun clear()

    fun clearMessage()

    /** The route as drawn on the map; empty when there is nothing to draw. */
    val routeShape: List<Coordinate>
}

/**
 * Whether this trip can be watched for arrival, and whether it is (Phase 18, recovery audit).
 *
 * Only a *shared* trip can be: the server ends the check-in when the trip reports arriving, and the
 * phone reports progress only for a trip it shares. Offering it on an unshared trip would promise an
 * arrival nobody could observe -- and then a false "missed" alarm.
 */
sealed interface TripWatchState {
    /** No backend, or no running trip. */
    data object NotOffered : TripWatchState

    /** Running, but not shared with anybody yet. */
    data object NeedsSharing : TripWatchState

    data class Offer(val circleName: UiText) : TripWatchState

    data class Watching(val circleName: UiText, val until: java.time.Instant) : TripWatchState
}
