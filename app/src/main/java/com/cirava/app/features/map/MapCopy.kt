package com.cirava.app.features.map

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.features.location.LocationCopy
import java.time.Instant
import kotlin.time.toKotlinDuration

/** Every sentence the map says about other people's data, in one place, so none of it is improvised in a composable. */
object MapCopy {

    fun scope(scope: MapScope, circles: List<CircleChoice>): UiText = when (scope) {
        MapScope.Everyone -> res(R.string.map_copy_everyone)
        is MapScope.Circle -> circles.firstOrNull { it.id == scope.id }?.name?.raw() ?: res(R.string.map_copy_everyone)
    }

    /** How current the picture is. Never erases what is shown; dates it. */
    fun note(note: ConfirmationNote, now: Instant): UiText {
        val problem = note.problem ?: return res(R.string.map_copy_checking)
        val dated = note.confirmedAt?.let { res(R.string.map_copy_last_confirmed, LocationCopy.age(java.time.Duration.between(it, now).toKotlinDuration())) }
            ?: res(R.string.map_copy_nothing_confirmed)
        val why = when (problem) {
            RemoteLocationUnavailableReason.Offline -> res(R.string.map_copy_why_offline)
            RemoteLocationUnavailableReason.ServerUnavailable -> res(R.string.map_copy_why_server_unavailable)
            RemoteLocationUnavailableReason.SessionEnded -> res(R.string.map_copy_why_session_ended)
            RemoteLocationUnavailableReason.RateLimited -> res(R.string.map_copy_why_rate_limited)
            RemoteLocationUnavailableReason.NotAuthorized -> res(R.string.map_copy_why_not_authorized)
            RemoteLocationUnavailableReason.SharingEnded, RemoteLocationUnavailableReason.NeverPublished -> null
        }
        return if (why == null) dated else res(R.string.map_copy_dated_because, dated, why)
    }

    fun nobodyInScope(scope: MapScope, circles: List<CircleChoice>): UiText = when (scope) {
        MapScope.Everyone -> res(R.string.map_copy_nobody_everyone)
        is MapScope.Circle -> res(R.string.map_copy_nobody_in_circle, scope(scope, circles))
    }

    val NO_BACKEND: UiText = res(R.string.map_copy_no_backend)
    val NO_CIRCLES: UiText = res(R.string.map_copy_no_circles)
    val NOT_CONFIGURED_TITLE: UiText = res(R.string.map_copy_not_configured_title)
    val NOT_CONFIGURED_BODY: UiText = res(R.string.map_copy_not_configured_body)
    val LOADING: UiText = res(R.string.map_copy_loading)
    val SLOW: UiText = res(R.string.map_copy_slow)
}
