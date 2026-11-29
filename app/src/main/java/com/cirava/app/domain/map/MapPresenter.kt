package com.cirava.app.domain.map

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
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
        val label = UiText.Join(
            listOfNotNull(
                res(if (own.isLastKnown) R.string.map_marker_you_last_known else R.string.map_marker_you),
                freshness?.let(::freshnessLabel),
                own.ageLabel
            ),
            R.string.list_separator_dot
        )
        val description = res(
            R.string.map_marker_sentence,
            UiText.Join(
                listOfNotNull(
                    res(if (own.isLastKnown) R.string.map_marker_your_last_known_location else R.string.map_marker_your_location),
                    own.ageLabel?.let { res(R.string.map_marker_updated, it) },
                    freshness?.let(::freshnessInline),
                    mode?.let(::modeLabel),
                    own.accuracyRadiusMeters?.let { plural(R.plurals.map_marker_within_metres, it.toInt(), it.toInt()) }
                ),
                R.string.list_separator_comma
            )
        )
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
            capturedAt = own.capturedAt,
            pinDescription = res(
                R.string.map_marker_sentence,
                UiText.Join(
                    listOfNotNull(
                        res(if (own.isLastKnown) R.string.map_marker_your_last_known_location else R.string.map_marker_your_location),
                        freshness?.let(::freshnessInline),
                        mode?.let(::modeLabel)
                    ),
                    R.string.list_separator_comma
                )
            )
        )
    }

    fun placeMarker(place: Place): MapMarker = MapMarker(
        id = "place:${place.id.value}",
        kind = MarkerKind.Place,
        coordinate = place.coordinate,
        label = place.name.raw(),
        freshness = null,
        accuracyRadiusMeters = null,
        accuracyMode = null,
        isLastKnown = false,
        accessibleDescription = if (place.kind.isSingular) res(R.string.map_marker_place_singular, place.name, placeKindInline(place.kind))
            else res(R.string.map_marker_place, place.name),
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
        // A stale reading is drawn where it was taken, faded and labelled "Stale" with its age (2026-11-28): somebody
        // who is offline or has location off stays findable at their last known position, as the owner asked. It is
        // never called live: the freshness and age travel in the label, the pin and the sheet. (A person who paused
        // or stopped sharing has no reading at all: the server deletes it, so they are listed as not sharing.)
        val activity = ActivityCopy.labelAt(member.activity, now)
        val label = UiText.Join(
            listOfNotNull(member.account.value.raw(), freshnessLabel(freshness), p.ageLabel, activity),
            R.string.list_separator_dot
        )
        // Spoken after the position, because the position is what the marker is for, and with the
        // hedge attached: "probably cycling" without its reason reads as vagueness rather than as
        // the specific, permanent limit it is.
        val spokenActivity = ActivityCopy.labelAt(member.activity, now, inline = true)?.let { a ->
            ActivityCopy.certaintyNote(member.activity)?.let { res(R.string.map_marker_activity_with_note, a, it) } ?: a
        }
        val description = UiText.Join(
            listOfNotNull(
                member.account.value.raw(),
                p.ageLabel?.let { res(R.string.map_marker_updated, it) },
                freshnessInline(freshness),
                p.accuracyMode?.let(::modeLabel),
                spokenActivity,
                res(R.string.map_marker_shared_by_choice)
            ),
            R.string.list_separator_comma
        )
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
            activity = member.activity,
            pinDescription = UiText.Join(
                listOfNotNull(member.account.value.raw(), freshnessInline(freshness), p.accuracyMode?.let(::modeLabel), res(R.string.map_marker_shared_by_choice)),
                R.string.list_separator_comma
            ),
            battery = member.battery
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
                // A stale reading is drawn (faded, with its age), so it is not listed here.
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

    fun freshnessLabel(freshness: LocationFreshness): UiText = when (freshness) {
        LocationFreshness.Live -> res(R.string.map_freshness_live)
        LocationFreshness.Recent -> res(R.string.map_freshness_recent)
        LocationFreshness.Aging -> res(R.string.map_freshness_aging)
        LocationFreshness.Stale -> res(R.string.map_freshness_stale)
    }

    /** [freshnessLabel] inside a sentence, where English writes it in lower case. */
    fun freshnessInline(freshness: LocationFreshness): UiText = when (freshness) {
        LocationFreshness.Live -> res(R.string.map_freshness_live_inline)
        LocationFreshness.Recent -> res(R.string.map_freshness_recent_inline)
        LocationFreshness.Aging -> res(R.string.map_freshness_aging_inline)
        LocationFreshness.Stale -> res(R.string.map_freshness_stale_inline)
    }

    fun modeLabel(mode: LocationAccuracyMode): UiText = when (mode) {
        LocationAccuracyMode.Precise -> res(R.string.map_mode_precise)
        LocationAccuracyMode.Approximate -> res(R.string.map_mode_approximate)
        LocationAccuracyMode.Unknown -> res(R.string.map_mode_unknown)
    }

    private fun placeKindInline(kind: PlaceKind): UiText = when (kind) {
        PlaceKind.Home -> res(R.string.map_place_kind_home_inline)
        PlaceKind.School -> res(R.string.map_place_kind_school_inline)
        PlaceKind.Work -> res(R.string.map_place_kind_work_inline)
        PlaceKind.Custom -> res(R.string.map_place_kind_custom_inline)
    }
}
