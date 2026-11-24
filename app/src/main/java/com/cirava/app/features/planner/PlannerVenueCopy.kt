package com.cirava.app.features.planner

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.domain.place.search.PlaceSearchError

/**
 * The sentences the gathering-creation and venue-picker screens say (docs/adr/0046).
 *
 * Separate from [PlannerCopy] only because that object is already long; the rules are the same ones
 * this product follows everywhere — claim exactly what is known, never show an identifier, and when
 * something is not available say so rather than presenting a control that cannot work.
 */
object PlannerVenueCopy {

    val CREATE_TITLE: UiText = res(R.string.planner_venue_create_title_new_gathering)
    val CREATE_TITLE_LABEL: UiText = res(R.string.planner_venue_create_title_label_what_is_it)
    val CREATE_WHEN: UiText = res(R.string.planner_venue_create_when_when)
    val CREATE_WHERE: UiText = res(R.string.planner_venue_create_where_where)
    val CREATE_INVITE: UiText = res(R.string.planner_venue_create_invite_who)
    val EDIT_TITLE: UiText = res(R.string.planner_venue_edit_title)
    val EDIT_SAVE: UiText = res(R.string.planner_venue_edit_save)
    val CREATE_SAVE: UiText = res(R.string.planner_venue_create_save_create_gathering)

    val ADD_VENUE: UiText = res(R.string.planner_venue_add_venue_add_a_venue)
    val CHANGE_VENUE: UiText = res(R.string.planner_venue_change_venue_change_venue)
    val NO_VENUE: UiText = res(R.string.planner_venue_no_venue_no_venue_yet_a_gathering)

    /**
     * The one caveat worth stating at creation: a venue is what makes Navigate possible later, and a
     * gathering without one is perfectly valid. Said so that leaving it out is a choice rather than
     * something somebody discovers afterwards.
     */
    val VENUE_EXPLAINS_NAVIGATE: UiText = res(R.string.planner_venue_venue_explains_navigate_with_a_venue_everyone_invited)

    val ALL_DAY: UiText = res(R.string.planner_venue_all_day_all_day)

    /** What stops a gathering being created, as the one next thing rather than a list. */
    fun blocker(hasTitle: Boolean, hasCircle: Boolean, inPast: Boolean = false): UiText? = when {
        !hasCircle -> res(R.string.planner_venue_blocker_has_circle)
        !hasTitle -> res(R.string.planner_venue_blocker_has_title)
        // Said before saving rather than discovered afterwards: nobody means to invite their family
        // to something that already started.
        inPast -> res(R.string.planner_venue_blocker_in_past)
        else -> null
    }

    // ---- the picker --------------------------------------------------------------------------------

    val VENUE_TITLE: UiText = res(R.string.planner_venue_venue_title_where_is_it)
    val VENUE_USE: UiText = res(R.string.planner_venue_venue_use_use_this_place)
    val VENUE_SEARCH_LABEL: UiText = res(R.string.planner_venue_venue_search_label_search_for_a_place)
    val VENUE_SEARCH_HINT: UiText = res(R.string.planner_venue_venue_search_hint_start_typing_a_name_or)

    val VENUE_SEARCH_UNAVAILABLE: UiText = res(R.string.planner_venue_venue_search_unavailable_place_search_isn_t_available)
    val VENUE_SEARCH_UNAVAILABLE_DETAIL: UiText = res(R.string.planner_venue_venue_search_unavailable_detail_this_build_has_no_place)

    val VENUE_MAP_HINT: UiText = res(R.string.planner_venue_venue_map_hint_open_the_map_and_press)
    val VENUE_OPEN_MAP: UiText = res(R.string.planner_venue_venue_open_map_open_the_map)

    /** A point has no name, so the person gives it one — coordinates are not a place anybody recognises. */
    val VENUE_POINT_LABEL: UiText = res(R.string.planner_venue_venue_point_label_what_should_people_call_it)

    val VENUE_NO_SAVED: UiText = res(R.string.planner_venue_venue_no_saved_you_haven_t_saved_any)

    /**
     * The Phase 15 decision, said out loud where it would otherwise surprise somebody: saved places
     * are private to the phone that holds them, so choosing one copies its name and position into the
     * gathering rather than sharing the place itself.
     */
    val VENUE_SAVED_NOTE: UiText = res(R.string.planner_venue_venue_saved_note_your_saved_places_stay_private)

    /** Why search failed, in the terms the place-search screen already uses. No provider text. */
    fun venueSearchError(error: PlaceSearchError): UiText = when (error) {
        PlaceSearchError.NotConfigured -> VENUE_SEARCH_UNAVAILABLE
        PlaceSearchError.NoNetwork -> res(R.string.planner_venue_venue_search_error_no_network)
        PlaceSearchError.Timeout -> res(R.string.planner_venue_venue_search_error_timeout)
        PlaceSearchError.QuotaExceeded -> res(R.string.planner_venue_venue_search_error_quota_exceeded)
        PlaceSearchError.NoResults -> res(R.string.planner_venue_venue_search_error_no_results)
        PlaceSearchError.ProviderError -> res(R.string.planner_venue_venue_search_error_provider_error)
    }
}
