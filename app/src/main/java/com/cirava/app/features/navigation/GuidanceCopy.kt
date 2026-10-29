package com.cirava.app.features.navigation

import com.cirava.app.domain.navigation.ArrivalState
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.GuidanceAvailability
import com.cirava.app.domain.navigation.GuidanceFailure
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.RouteError
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Every sentence the navigation surfaces say, in one place. None of it improvises in a
 * composable, and none of it states a time or a distance Cirava cannot stand behind
 * (docs/adr/0043).
 */
object GuidanceCopy {

    const val NO_POSITION = "Cirava needs your position to plan a route. Turn on your location first."
    const val NO_ROUTING = "Route planning isn't available on this build — it needs the Cirava service."
    const val NAV_NOT_CONFIGURED = "Turn-by-turn navigation isn't available on this build."

    // Sharing failures are said plainly rather than swallowed: a person who believes their family
    // can see them, when nobody can, has been misled about the one thing they asked for.
    const val SHARING_FAILED = "Cirava couldn't share this trip. Nobody has been told about it."

    const val WATCHING = "Your circle will be told if you don't arrive. It ends by itself when you get there."
    const val WATCH_ENDED_UNSHARED = "You stopped sharing this trip, so Cirava can't see you arrive. The check-in was cancelled."
    const val DEVIATED = "You're well off the route you set out on, so your circle has been asked to look. If you're okay, say so in Safety."
    const val REVOKE_FAILED = "Cirava couldn't stop the sharing. It's still shared — try again."

    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

    fun distance(metres: Int): String = when {
        metres < 950 -> "$metres m"
        else -> String.format(Locale.getDefault(), "%.1f km", metres / 1000.0)
    }

    fun duration(seconds: Long): String {
        val minutes = (seconds + 30) / 60
        return when {
            minutes < 1 -> "under a minute"
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }

    /**
     * The arrival time, or the honest refusal to state one. A stale ETA is never shown as
     * a clock time — [EtaSnapshot.isPresentable] decides, and this says what is left.
     */
    fun eta(eta: EtaSnapshot?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        if (eta == null) return "No estimate yet"
        if (!eta.isPresentable(now)) return "Estimate is out of date"
        val arrival = time.withZone(zone).format(eta.arrivalAt)
        val suffix = when (eta.source) {
            EtaSource.LiveRoute -> ""
            EtaSource.PlannedDuration -> " · as planned"
            EtaSource.Derived -> " · estimated on this phone"
        }
        return "Arriving about $arrival$suffix"
    }

    fun tripState(state: TripState): String = when (state) {
        TripState.Planned -> "Ready to go"
        TripState.Started -> "Starting — waiting for a good fix"
        TripState.Active -> "On the way"
        TripState.Arriving -> "Almost there"
        TripState.Completed -> "Arrived"
        TripState.Cancelled -> "Trip cancelled"
        TripState.Abandoned -> "Trip stopped: Cirava lost your location"
        TripState.Failed -> "Trip couldn't continue"
    }

    fun arrival(state: ArrivalState): String? = when (state) {
        ArrivalState.Approaching -> null
        ArrivalState.Arrived -> "You're here"
        ArrivalState.Uncertain -> "You're close — the position isn't accurate enough to be sure"
    }

    fun mode(mode: TravelMode): String = when (mode) {
        TravelMode.Drive -> "Driving"
        TravelMode.Walk -> "Walking"
        TravelMode.Cycle -> "Cycling"
    }

    fun routeError(error: RouteError): String = when (error) {
        RouteError.NotConfigured -> NO_ROUTING
        RouteError.NoNetwork -> "You're offline, so no route could be planned. Your last route is still shown."
        RouteError.Timeout -> "Planning took too long. Try again."
        RouteError.QuotaExceeded -> "Route planning is busy. Try again shortly."
        RouteError.NoRouteFound -> "There's no route there for that way of travelling."
        RouteError.DestinationUnreachable -> "That destination can't be routed to."
        RouteError.NotAuthorized -> "Sign in again to plan a route."
        RouteError.ProviderError -> "Route planning couldn't answer. Try again."
    }

    /** What to say when guidance cannot start. Null when it can — there is nothing to explain. */
    fun unavailable(status: GuidanceStatus): String? = when (status.availability) {
        GuidanceAvailability.Ready -> status.failure?.let(::failure)
        GuidanceAvailability.TermsNotAccepted -> "Google's navigation terms need accepting before turn-by-turn can start."
        GuidanceAvailability.NotConfigured -> NAV_NOT_CONFIGURED
        GuidanceAvailability.NotAuthorized -> "This build isn't entitled to turn-by-turn navigation."
        GuidanceAvailability.LocationPermissionMissing -> "Turn-by-turn needs location permission."
        GuidanceAvailability.NetworkError -> "Navigation couldn't be reached. Route preview still works."
    }

    fun failure(failure: GuidanceFailure): String = when (failure) {
        GuidanceFailure.NoRouteFound -> "Navigation found no route there."
        GuidanceFailure.NetworkError -> "Navigation lost its connection."
        GuidanceFailure.LocationUnknown -> "Navigation can't tell where you are yet."
        GuidanceFailure.LocationDisabled -> "Location is off, so navigation can't guide you."
        GuidanceFailure.QuotaExceeded -> "Navigation is unavailable right now."
        GuidanceFailure.DestinationRejected -> "Navigation wouldn't accept that destination."
        GuidanceFailure.Cancelled -> "Navigation was cancelled."
        GuidanceFailure.Unknown -> "Navigation couldn't start."
    }
}
