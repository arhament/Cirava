package com.cirava.app.features.map

import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.features.location.LocationCopy
import java.time.Instant
import kotlin.time.toKotlinDuration

/** Every sentence the map says about other people's data, in one place, so none of it is improvised in a composable. */
object MapCopy {

    fun scope(scope: MapScope, circles: List<CircleChoice>): String = when (scope) {
        MapScope.Everyone -> "Everyone"
        is MapScope.Circle -> circles.firstOrNull { it.id == scope.id }?.name ?: "Everyone"
    }

    /** How current the picture is. Never erases what is shown; dates it. */
    fun note(note: ConfirmationNote, now: Instant): String {
        val problem = note.problem ?: return "Checking who's sharing with you…"
        val dated = note.confirmedAt?.let { "Showing what was last confirmed " + LocationCopy.age(java.time.Duration.between(it, now).toKotlinDuration()) }
            ?: "Nothing confirmed yet"
        val why = when (problem) {
            RemoteLocationUnavailableReason.Offline -> "you're offline"
            RemoteLocationUnavailableReason.ServerUnavailable -> "Cirava couldn't be reached"
            RemoteLocationUnavailableReason.SessionEnded -> "this device is signed out"
            RemoteLocationUnavailableReason.RateLimited -> "too many requests, waiting a moment"
            RemoteLocationUnavailableReason.NotAuthorized -> "the server refused"
            RemoteLocationUnavailableReason.SharingEnded, RemoteLocationUnavailableReason.NeverPublished -> ""
        }
        return if (why.isEmpty()) dated else "$dated — $why"
    }

    fun nobodyInScope(scope: MapScope, circles: List<CircleChoice>): String = when (scope) {
        MapScope.Everyone -> "No one is sharing their location with you right now. Sharing is each person's own choice, made per person on their Location screen."
        is MapScope.Circle -> "No one in “${scope(scope, circles)}” is sharing their location with you right now."
    }

    const val NO_BACKEND = "Other people appear here only when they have chosen to share with you. This build has no Cirava service, so nobody can yet."
    const val NO_CIRCLES = "You're not in a circle yet. Circles are where sharing starts — create one or join with an invitation."
    const val NOT_CONFIGURED_TITLE = "Map isn't configured on this build"
    const val NOT_CONFIGURED_BODY = "No Maps key was provided when this build was made, so no map is loaded. Your location, the people sharing with you and your saved places still work below."
    const val LOADING = "Loading map…"
    const val SLOW = "The map is taking a while to load. Everything below still works; check your connection if it doesn't appear."
}
