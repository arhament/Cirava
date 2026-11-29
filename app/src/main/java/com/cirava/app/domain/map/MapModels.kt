package com.cirava.app.domain.map

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind

/** Whether the map can be rendered at all. Read from the build, never assumed. */
enum class MapAvailability {
    /** No API key was configured for this build. The map is not initialised; the screen says so. */
    NotConfigured,
    Available
}

/** The one thing the app's map configuration can be asked. Implemented by reading the manifest. */
fun interface MapConfiguration {
    fun availability(): MapAvailability
}

enum class MarkerKind {
    OwnLocation,
    Place,
    Member
}

/**
 * One thing to draw, and everything a renderer needs to draw it honestly. Built only
 * by [MapPresenter] from Phase 5's presentation model, places and authorized member
 * locations; contains no platform, provider or authorization internals.
 *
 * The rule a renderer keeps: a coordinate is never drawn without its freshness and
 * accuracy where they apply, and [accessibleDescription] is the whole truth in words.
 */
data class MapMarker(
    val id: String,
    val kind: MarkerKind,
    val coordinate: Coordinate,
    val label: UiText,
    val freshness: LocationFreshness?,
    val accuracyRadiusMeters: Float?,
    val accuracyMode: LocationAccuracyMode?,
    val isLastKnown: Boolean,
    val accessibleDescription: UiText,
    val placeId: PlaceId? = null,
    val account: AccountId? = null,
    /** For a place marker: what it means to its owner, so the glyph can say so. */
    val placeKind: PlaceKind? = null,
    /** For a location marker: the reading's age in words, as the presentation carried it. */
    val ageLabel: UiText? = null,
    /** When the reading was captured. Carried so a destination made from it knows its own age. */
    val capturedAt: java.time.Instant? = null,
    /**
     * What the person was doing, when the phone concluded anything (docs/adr/0046).
     *
     * Null is the ordinary case and means **not known** — a tunnel, a flat battery, a closed app, or
     * simply a build without the classifier. It is never rendered as "stationary": inventing a claim
     * about somebody's body from the absence of data is the one thing this model exists to prevent.
     */
    val activity: com.cirava.app.domain.activity.ActivityReading? = null,
    /**
     * What TalkBack says for the pin itself: [accessibleDescription] without anything that ages. The maps library
     * reads a pin's description once, when it is drawn, so "updated 8 min ago" was still said of a live person
     * (found 2026-11-24). The age is in the sheet, which is always current.
     */
    val pinDescription: UiText = accessibleDescription,
    /** For a person: their battery, when their phone sent it (2026-11-29). */
    val battery: BatteryReading? = null
)

/** Where the camera looks. Owned by the ViewModel; the renderer follows it and reports gestures back. */
data class MapViewport(val center: Coordinate, val zoom: Float) {
    init {
        require(zoom in MIN_ZOOM..MAX_ZOOM) { "zoom must be within [$MIN_ZOOM, $MAX_ZOOM]" }
    }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 21f
        const val WORLD_ZOOM = 2f
        const val PLACE_ZOOM = 16f
        const val LOCATION_ZOOM = 16f

        /** Nothing to look at yet: a neutral world view, not a fake position. */
        val World = MapViewport(Coordinate(20.0, 0.0), WORLD_ZOOM)
    }
}

/**
 * Another person's location as this app would receive it, with the authorization
 * decision already made by the evaluator. There is no producer of these without a
 * backend; the type exists so the presenter's suppression rule is real and tested.
 */
data class MemberLocation(
    val account: AccountId,
    val presentation: LocationPresentationModel,
    val decision: Decision,
    /** Their activity, if they published one and this viewer may see their location at all. */
    val activity: com.cirava.app.domain.activity.ActivityReading? = null,
    /** Their battery, under the same grant (2026-11-29). */
    val battery: BatteryReading? = null
)

/** A person's battery as their phone last said (2026-11-29). [at] tells a current reading from an old one. */
data class BatteryReading(val percent: Int, val charging: Boolean?, val at: java.time.Instant) {
    init { require(percent in 0..100) }
}

/** Why a person the viewer knows about is not drawn. Each is a fact the viewer is entitled to, and nothing more. */
enum class HiddenReason {
    /** Their last reading is too old to draw as a position; the age is shown instead. */
    Stale,
    /** They have not chosen to share with this viewer (no grant, or it was refused by the server). */
    NotSharedWithYou,
    /** They share, but nothing has been published since their sharing began. */
    NeverShared,
    /** They stopped sharing, or their sharing expired. */
    SharingEnded,
    /** The server refused for a reason it did not name. */
    Unknown;

    companion object {
        fun from(reason: RemoteLocationUnavailableReason): HiddenReason = when (reason) {
            RemoteLocationUnavailableReason.NotAuthorized -> NotSharedWithYou
            RemoteLocationUnavailableReason.SharingEnded -> SharingEnded
            RemoteLocationUnavailableReason.NeverPublished -> NeverShared
            RemoteLocationUnavailableReason.Offline,
            RemoteLocationUnavailableReason.ServerUnavailable,
            RemoteLocationUnavailableReason.SessionEnded,
            RemoteLocationUnavailableReason.RateLimited -> Unknown
        }
    }
}

/**
 * A person the map knows about and deliberately does not draw. The screen lists these
 * beside the drawn ones so an absence is never a mystery — and never a coordinate.
 */
data class HiddenPerson(
    val account: AccountId,
    val reason: HiddenReason,
    /** Only for [HiddenReason.Stale]: how old the last reading is, in words. */
    val ageLabel: UiText? = null
) {
    val description: UiText
        get() = when (reason) {
            HiddenReason.Stale -> ageLabel?.let { res(R.string.map_hidden_stale_aged, it) } ?: res(R.string.map_hidden_stale)
            HiddenReason.NotSharedWithYou -> res(R.string.map_hidden_not_shared)
            HiddenReason.NeverShared -> res(R.string.map_hidden_never_shared)
            HiddenReason.SharingEnded -> res(R.string.map_hidden_sharing_ended)
            HiddenReason.Unknown -> res(R.string.map_hidden_unknown)
        }
}
