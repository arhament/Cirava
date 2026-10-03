package com.cirava.app.domain.map

import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.features.location.ActivityCopy
import java.time.Instant
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceRules

/**
 * Turns what Cirava knows into what the map may draw. Pure and total: the same
 * inputs always yield the same markers, and nothing is drawn that the inputs do not
 * justify.
 *
 * - The own-location marker exists only when the presentation carries a coordinate,
 *   which Phase 5 guarantees means permission, services and a sample. Its freshness,
 *   accuracy mode and radius are copied, never inferred; a last-known position keeps
 *   that flag.
 * - A place marker is one saved place. Visibility is decided before this by
 *   `PlaceService.visibleTo`; the presenter draws what it is given.
 * - A member marker exists only when the evaluator's decision is `Allowed`, the
 *   member's presentation carries a coordinate, and it is not `Stale`. A denied
 *   decision, a missing position or a stale one all suppress the marker — the camera
 *   never reveals someone by including their coordinates.
 */
object MapPresenter {

    const val OWN_MARKER_ID = "own"

    fun markers(
        own: LocationPresentationModel,
        places: List<Place>,
        members: List<MemberLocation>,
        /** Passed in so a test can pin the staleness of an activity reading rather than race a clock. */
        now: Instant = Instant.now()
    ): List<MapMarker> = buildList {
        ownMarker(own)?.let(::add)
        places.forEach { add(placeMarker(it)) }
        members.forEach { member -> memberMarker(member, now)?.let(::add) }
    }

    fun ownMarker(own: LocationPresentationModel): MapMarker? {
        val coordinate = own.coordinate ?: return null
        val freshness = own.freshness
        val mode = own.accuracyMode
        val label = buildString {
            append(if (own.isLastKnown) "You · last known" else "You")
            freshness?.let { append(" · ").append(freshnessLabel(it)) }
            own.ageLabel?.let { append(" · ").append(it) }
        }
        val description = buildString {
            append(if (own.isLastKnown) "Your last known location" else "Your location")
            own.ageLabel?.let { append(", updated ").append(it) }
            freshness?.let { append(", ").append(freshnessLabel(it).lowercase()) }
            mode?.let { append(", ").append(modeLabel(it)) }
            own.accuracyRadiusMeters?.let { append(", within about ").append(it.toInt()).append(" metres") }
            append(".")
        }
        return MapMarker(
            id = OWN_MARKER_ID,
            kind = MarkerKind.OwnLocation,
            coordinate = coordinate,
            label = label,
            freshness = freshness,
            accuracyRadiusMeters = own.accuracyRadiusMeters,
            accuracyMode = mode,
            isLastKnown = own.isLastKnown,
            accessibleDescription = description,
            ageLabel = own.ageLabel,
            capturedAt = own.capturedAt
        )
    }

    fun placeMarker(place: Place): MapMarker = MapMarker(
        id = "place:${place.id.value}",
        kind = MarkerKind.Place,
        coordinate = place.coordinate,
        label = place.name,
        freshness = null,
        accuracyRadiusMeters = null,
        accuracyMode = null,
        isLastKnown = false,
        accessibleDescription = (if (place.kind.isSingular) "${place.name}, your ${PlaceRules.label(place.kind).lowercase()}. " else "${place.name}. ") + "Private place, added by you.",
        placeId = place.id,
        placeKind = place.kind
    )

    /**
     * One person as the viewer is allowed to see them.
     *
     * The activity line is added here rather than in the screen so the map, the location list and a
     * marker's accessible description all say the same thing. It is **appended** to the existing
     * label rather than replacing any of it: a position still has to carry its freshness and its age
     * whatever somebody is doing, and "Driving" next to a four-minute-old dot would read as current.
     * `ActivityCopy.labelAt` is what decides that, and it says *when* rather than *what* past two
     * minutes.
     */
    fun memberMarker(member: MemberLocation, now: Instant = Instant.now()): MapMarker? {
        if (member.decision !is Decision.Allowed) return null
        val p = member.presentation
        val coordinate = p.coordinate ?: return null
        val freshness = p.freshness ?: return null
        if (freshness == LocationFreshness.Stale) return null
        val activity = ActivityCopy.labelAt(member.activity, now)
        val label = "${member.account.value} · ${freshnessLabel(freshness)}" +
            (p.ageLabel?.let { " · $it" } ?: "") +
            (activity?.let { " · $it" } ?: "")
        val description = buildString {
            append(member.account.value)
            p.ageLabel?.let { append(", updated ").append(it) }
            append(", ").append(freshnessLabel(freshness).lowercase())
            p.accuracyMode?.let { append(", ").append(modeLabel(it)) }
            // Spoken after the position, because the position is what the marker is for, and with the
            // hedge attached: "probably cycling" without its reason reads as vagueness rather than as
            // the specific, permanent limit it is.
            activity?.let { append(", ").append(it.lowercase()) }
            ActivityCopy.certaintyNote(member.activity)?.let { append(" ").append(it) }
            append(", shared with you by their choice.")
        }
        return MapMarker(
            id = "member:${member.account.value}",
            kind = MarkerKind.Member,
            coordinate = coordinate,
            label = label,
            freshness = freshness,
            accuracyRadiusMeters = p.accuracyRadiusMeters,
            accuracyMode = p.accuracyMode,
            isLastKnown = p.isLastKnown,
            accessibleDescription = description,
            account = member.account,
            ageLabel = p.ageLabel,
            capturedAt = p.capturedAt,
            activity = member.activity
        )
    }

    /**
     * The people who are *not* drawn, each with the one reason the viewer may know
     * (Phase 13): a known member whose decision is not `Allowed` or whose reading is
     * stale, and every member the server listed as unavailable. The complement of
     * [markers] over the same inputs, so nobody silently disappears.
     */
    fun hidden(members: List<MemberLocation>, unavailable: List<Pair<AccountId, RemoteLocationUnavailableReason>>): List<HiddenPerson> = buildList {
        members.forEach { m ->
            when {
                m.decision !is Decision.Allowed -> add(HiddenPerson(m.account, HiddenReason.NotSharedWithYou))
                m.presentation.coordinate == null || m.presentation.freshness == null -> add(HiddenPerson(m.account, HiddenReason.NeverShared))
                m.presentation.freshness == LocationFreshness.Stale -> add(HiddenPerson(m.account, HiddenReason.Stale, m.presentation.ageLabel))
            }
        }
        // A member with a reading (drawn or not) outranks the server's older "unavailable" listing for the same person.
        val known = members.map { it.account }.toSet()
        unavailable.forEach { (account, reason) -> if (account !in known) add(HiddenPerson(account, HiddenReason.from(reason))) }
    }.distinctBy { it.account }

    /** Where to look first: the person, else their first place, else the world. Never a made-up position. */
    fun initialViewport(own: LocationPresentationModel, places: List<Place>): MapViewport = when {
        own.coordinate != null -> MapViewport(own.coordinate, MapViewport.LOCATION_ZOOM)
        places.isNotEmpty() -> MapViewport(places.first().coordinate, MapViewport.PLACE_ZOOM)
        else -> MapViewport.World
    }

    fun freshnessLabel(freshness: LocationFreshness): String = when (freshness) {
        LocationFreshness.Live -> "Live"
        LocationFreshness.Recent -> "Recent"
        LocationFreshness.Aging -> "Aging"
        LocationFreshness.Stale -> "Stale"
    }

    fun modeLabel(mode: LocationAccuracyMode): String = when (mode) {
        LocationAccuracyMode.Precise -> "precise"
        LocationAccuracyMode.Approximate -> "approximate"
        LocationAccuracyMode.Unknown -> "accuracy unknown"
    }
}
