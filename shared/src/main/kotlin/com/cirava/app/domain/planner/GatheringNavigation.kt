package com.cirava.app.domain.planner

import com.cirava.app.domain.navigation.DestinationSource
import com.cirava.app.domain.navigation.NavigationDestination

/**
 * The one seam between a gathering and getting to it (docs/adr/0044).
 *
 * The planner computes no route, holds no route and owns no trip. All it does is turn a
 * venue into the destination type Phase 14 already has, and hand it over; everything after
 * that — planning, alternatives, starting, guidance, ETA, arrival — is the trip flow that
 * already exists, unchanged. That is why this is a few lines and not a service.
 *
 * It lives in the planner rather than beside `NavigationDestination` to keep the dependency
 * pointing one way: the planner already knows about trips (an attendee's arrival is a trip
 * state), and navigation must not come to know about gatherings.
 */
object GatheringNavigation {

    /**
     * Where this gathering is, as a destination — or null when there is nowhere to go.
     *
     * Null in two cases, both of them real: a gathering with no venue yet (Cirava will not
     * invent a coordinate for "we'll sort it out nearer the time"), and one that has been
     * called off, which is not a place anybody should be driven to.
     *
     * **The label is the venue's, never the gathering's title.** A destination label is the
     * one piece of a trip that its viewers are shown, and the people a traveller shares a
     * trip with are not necessarily the people who were invited: "Mum's 60th" would travel
     * further than the host ever agreed to. The venue is where they are going, and it is
     * all a trip needs to say.
     *
     * @param linkToGathering whether this trip should be *known* to be to this gathering.
     *   True only where the traveller turned on "let them see you on the way", because the
     *   link is the mechanism by which the people at the gathering are told anything at all.
     *   With it false this is an ordinary journey to a place: the venue keeps its own
     *   provenance, no gathering id travels with the trip, and nobody is told about it.
     */
    fun destinationOf(gathering: Gathering, linkToGathering: Boolean): NavigationDestination? {
        if (gathering.isCancelled) return null
        val venue = gathering.venue ?: return null
        return NavigationDestination(
            // Trimmed before truncating: a label whose first eighty characters are all spaces
            // is blank, and a destination with no name is refused outright.
            label = venue.label.trim().take(NavigationDestination.MAX_LABEL_LENGTH),
            coordinate = venue.coordinate,
            source = if (linkToGathering) DestinationSource.Event else venue.source.asDestinationSource(),
            // A venue may carry a blank address; a destination may not, and the two limits differ.
            address = venue.address?.trim()?.takeIf { it.isNotEmpty() }?.take(NavigationDestination.MAX_ADDRESS_LENGTH),
            gatheringId = if (linkToGathering) gathering.id.value else null
        )
    }

    /** Where the coordinate came from, kept rather than flattened, for an unlinked journey. */
    private fun VenueSource.asDestinationSource(): DestinationSource = when (this) {
        VenueSource.SavedPlace -> DestinationSource.SavedPlace
        VenueSource.ProviderPlace -> DestinationSource.ProviderPlace
        VenueSource.MapPoint -> DestinationSource.MapPoint
    }
}
