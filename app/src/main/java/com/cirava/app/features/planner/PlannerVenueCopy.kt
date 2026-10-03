package com.cirava.app.features.planner

import com.cirava.app.domain.place.search.PlaceSearchError

/**
 * The sentences the gathering-creation and venue-picker screens say (docs/adr/0046).
 *
 * Separate from [PlannerCopy] only because that object is already long; the rules are the same ones
 * this product follows everywhere — claim exactly what is known, never show an identifier, and when
 * something is not available say so rather than presenting a control that cannot work.
 */
object PlannerVenueCopy {

    const val CREATE_TITLE = "New gathering"
    const val CREATE_TITLE_LABEL = "What is it?"
    const val CREATE_WHEN = "When"
    const val CREATE_WHERE = "Where"
    const val CREATE_INVITE = "Who"
    const val CREATE_SAVE = "Create gathering"

    const val ADD_VENUE = "Add a venue"
    const val CHANGE_VENUE = "Change venue"
    const val NO_VENUE = "No venue yet. A gathering works without one — it just can't offer directions."

    /**
     * The one caveat worth stating at creation: a venue is what makes Navigate possible later, and a
     * gathering without one is perfectly valid. Said so that leaving it out is a choice rather than
     * something somebody discovers afterwards.
     */
    const val VENUE_EXPLAINS_NAVIGATE = "With a venue, everyone invited gets a Navigate button."

    const val ALL_DAY = "All day"

    /** What stops a gathering being created, as the one next thing rather than a list. */
    fun blocker(hasTitle: Boolean, hasCircle: Boolean): String? = when {
        !hasCircle -> "Choose a circle first — a gathering belongs to one."
        !hasTitle -> "Give it a name, so everyone knows what it is."
        else -> null
    }

    // ---- the picker --------------------------------------------------------------------------------

    const val VENUE_TITLE = "Where is it?"
    const val VENUE_USE = "Use this place"
    const val VENUE_SEARCH_LABEL = "Search for a place"
    const val VENUE_SEARCH_HINT = "Start typing a name or an address."

    const val VENUE_SEARCH_UNAVAILABLE = "Place search isn't available on this build"
    const val VENUE_SEARCH_UNAVAILABLE_DETAIL =
        "This build has no place provider configured. You can still pick a point on the map or use one " +
            "of your saved places."

    const val VENUE_MAP_HINT = "Open the map and press and hold where the gathering is."
    const val VENUE_OPEN_MAP = "Open the map"

    /** A point has no name, so the person gives it one — coordinates are not a place anybody recognises. */
    const val VENUE_POINT_LABEL = "What should people call it?"

    const val VENUE_NO_SAVED = "You haven't saved any places yet."

    /**
     * The Phase 15 decision, said out loud where it would otherwise surprise somebody: saved places
     * are private to the phone that holds them, so choosing one copies its name and position into the
     * gathering rather than sharing the place itself.
     */
    const val VENUE_SAVED_NOTE =
        "Your saved places stay private. Choosing one copies its name and position into the gathering."

    /** Why search failed, in the terms the place-search screen already uses. No provider text. */
    fun venueSearchError(error: PlaceSearchError): String = when (error) {
        PlaceSearchError.NotConfigured -> VENUE_SEARCH_UNAVAILABLE
        PlaceSearchError.NoNetwork -> "You're offline, so search can't reach anything. The map and your saved places still work."
        PlaceSearchError.Timeout -> "Search took too long. Try again."
        PlaceSearchError.QuotaExceeded -> "Search isn't available right now. Try the map or a saved place."
        PlaceSearchError.NoResults -> "Nothing matched that. Try fewer words, or pick it on the map."
        PlaceSearchError.ProviderError -> "Search isn't working right now. Try the map or a saved place."
    }
}
