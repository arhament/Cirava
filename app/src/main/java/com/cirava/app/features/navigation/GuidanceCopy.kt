package com.cirava.app.features.navigation

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.res
import com.cirava.app.domain.navigation.ArrivalState
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.GuidanceAvailability
import com.cirava.app.domain.navigation.GuidanceFailure
import com.cirava.app.domain.navigation.GuidanceStatus
import com.cirava.app.domain.navigation.RouteError
import com.cirava.app.domain.navigation.TrafficDelay
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Every sentence the navigation surfaces say, in one place. None of it improvises in a
 * composable, and none of it states a time or a distance Cirava cannot stand behind
 * (docs/adr/0043).
 *
 * Chooses the sentence; `res/values/strings.xml` holds its words (docs/l10n/localization-plan.md).
 */
object GuidanceCopy {

    val NO_POSITION: UiText = res(R.string.guidance_copy_no_position)
    val NO_ROUTING: UiText = res(R.string.guidance_copy_no_routing)
    val NAV_NOT_CONFIGURED: UiText = res(R.string.guidance_copy_nav_not_configured)

    // Sharing failures are said plainly rather than swallowed: a person who believes their family
    // can see them, when nobody can, has been misled about the one thing they asked for.
    val SHARING_FAILED: UiText = res(R.string.guidance_copy_sharing_failed)

    val WATCHING: UiText = res(R.string.guidance_copy_watching)
    val WATCH_ENDED_UNSHARED: UiText = res(R.string.guidance_copy_watch_ended_unshared)
    val DEVIATED: UiText = res(R.string.guidance_copy_deviated)
    val REVOKE_FAILED: UiText = res(R.string.guidance_copy_revoke_failed)

    private val time get() = com.cirava.app.core.design.component.PhoneClock.shortTime()

    fun distance(metres: Int): UiText = when {
        metres < 950 -> res(R.string.guidance_copy_distance_metres, metres)
        else -> res(R.string.guidance_copy_distance_km, metres / 1000.0)
    }

    fun duration(seconds: Long): UiText {
        val minutes = (seconds + 30) / 60
        return when {
            minutes < 1 -> res(R.string.guidance_copy_duration_under_a_minute)
            minutes < 60 -> plural(R.plurals.guidance_copy_duration_minutes, minutes.toInt(), minutes)
            minutes % 60 == 0L -> plural(R.plurals.guidance_copy_duration_hours, (minutes / 60).toInt(), minutes / 60)
            else -> res(R.string.guidance_copy_duration_hours_minutes, minutes / 60, minutes % 60)
        }
    }

    /**
     * The arrival time, or the honest refusal to state one. A stale ETA is never shown as
     * a clock time — [EtaSnapshot.isPresentable] decides, and this says what is left.
     */
    fun eta(eta: EtaSnapshot?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): UiText {
        if (eta == null) return res(R.string.guidance_copy_eta_none)
        if (!eta.isPresentable(now)) return res(R.string.guidance_copy_eta_out_of_date)
        val arrival = time.withZone(zone).format(eta.arrivalAt)
        return when (eta.source) {
            EtaSource.LiveRoute -> res(R.string.guidance_copy_eta_arriving, arrival)
            EtaSource.PlannedDuration -> res(R.string.guidance_copy_eta_arriving_as_planned, arrival)
            EtaSource.Derived -> res(R.string.guidance_copy_eta_arriving_estimated_here, arrival)
        }
    }

    fun tripState(state: TripState): UiText = when (state) {
        TripState.Planned -> res(R.string.guidance_copy_trip_planned)
        TripState.Started -> res(R.string.guidance_copy_trip_started)
        TripState.Active -> res(R.string.guidance_copy_trip_active)
        TripState.Arriving -> res(R.string.guidance_copy_trip_arriving)
        TripState.Completed -> res(R.string.guidance_copy_trip_completed)
        TripState.Cancelled -> res(R.string.guidance_copy_trip_cancelled)
        TripState.Abandoned -> res(R.string.guidance_copy_trip_abandoned)
        TripState.Failed -> res(R.string.guidance_copy_trip_failed)
    }

    fun arrival(state: ArrivalState): UiText? = when (state) {
        ArrivalState.Approaching -> null
        ArrivalState.Arrived -> res(R.string.guidance_copy_arrival_arrived)
        ArrivalState.Uncertain -> res(R.string.guidance_copy_arrival_uncertain)
    }

    fun mode(mode: TravelMode): UiText = when (mode) {
        TravelMode.Drive -> res(R.string.guidance_copy_mode_drive)
        TravelMode.Walk -> res(R.string.guidance_copy_mode_walk)
        TravelMode.Cycle -> res(R.string.guidance_copy_mode_cycle)
    }

    /** The provider's traffic level in words, or null when it gave none. Nothing here implies a number. */
    fun delay(delay: TrafficDelay): UiText? = when (delay) {
        TrafficDelay.Unknown -> null
        TrafficDelay.Light -> res(R.string.guidance_copy_traffic_light)
        TrafficDelay.Medium -> res(R.string.guidance_copy_traffic_medium)
        TrafficDelay.Heavy -> res(R.string.guidance_copy_traffic_heavy)
    }

    /** "2.4 km left", with the traffic after it when the provider reported any. */
    fun remaining(metres: Int, delay: TrafficDelay): UiText = delay(delay)
        ?.let { res(R.string.guidance_copy_left_with_traffic, distance(metres), it) }
        ?: res(R.string.guidance_copy_left, distance(metres))

    /** "Driving · 2.4 km · 12 min". */
    fun routeSummary(mode: TravelMode, metres: Int, seconds: Long): UiText =
        res(R.string.guidance_copy_route_summary, mode(mode), distance(metres), duration(seconds))

    /** A route choice: its provider label, or its length, then how long it takes. */
    fun routeOption(label: String?, metres: Int, seconds: Long): UiText =
        res(R.string.guidance_copy_route_option, label ?: distance(metres), duration(seconds))

    fun routeError(error: RouteError): UiText = when (error) {
        RouteError.NotConfigured -> NO_ROUTING
        RouteError.NoNetwork -> res(R.string.guidance_copy_route_error_no_network)
        RouteError.Timeout -> res(R.string.guidance_copy_route_error_timeout)
        RouteError.QuotaExceeded -> res(R.string.guidance_copy_route_error_quota)
        RouteError.NoRouteFound -> res(R.string.guidance_copy_route_error_no_route)
        RouteError.DestinationUnreachable -> res(R.string.guidance_copy_route_error_unreachable)
        RouteError.NotAuthorized -> res(R.string.guidance_copy_route_error_not_authorized)
        RouteError.ProviderError -> res(R.string.guidance_copy_route_error_provider)
    }

    /** What to say when guidance cannot start. Null when it can — there is nothing to explain. */
    fun unavailable(status: GuidanceStatus): UiText? = when (status.availability) {
        GuidanceAvailability.Ready -> status.failure?.let(::failure)
        GuidanceAvailability.TermsNotAccepted -> res(R.string.guidance_copy_unavailable_terms)
        GuidanceAvailability.NotConfigured -> NAV_NOT_CONFIGURED
        GuidanceAvailability.NotAuthorized -> res(R.string.guidance_copy_unavailable_not_authorized)
        GuidanceAvailability.LocationPermissionMissing -> res(R.string.guidance_copy_unavailable_permission)
        GuidanceAvailability.NetworkError -> res(R.string.guidance_copy_unavailable_network)
    }

    fun failure(failure: GuidanceFailure): UiText = when (failure) {
        GuidanceFailure.NoRouteFound -> res(R.string.guidance_copy_failure_no_route)
        GuidanceFailure.NetworkError -> res(R.string.guidance_copy_failure_network)
        GuidanceFailure.LocationUnknown -> res(R.string.guidance_copy_failure_location_unknown)
        GuidanceFailure.LocationDisabled -> res(R.string.guidance_copy_failure_location_disabled)
        GuidanceFailure.QuotaExceeded -> res(R.string.guidance_copy_failure_quota)
        GuidanceFailure.DestinationRejected -> res(R.string.guidance_copy_failure_destination_rejected)
        GuidanceFailure.Cancelled -> res(R.string.guidance_copy_failure_cancelled)
        GuidanceFailure.Unknown -> res(R.string.guidance_copy_failure_unknown)
    }
}
