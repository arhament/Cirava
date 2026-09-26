package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.search.PlaceDetails
import java.time.Instant

/**
 * Where a destination came from. Only sources with a real producer exist: a place the
 * person saved, a suggestion they picked from provider search, a point they chose on the
 * map, a circle member whose location they are authorised to see, or a gathering the
 * family has planned.
 */
enum class DestinationSource {
    SavedPlace,
    ProviderPlace,
    MapPoint,
    Member,

    /**
     * A gathering's venue (docs/adr/0044). A source of its own rather than a flag, because
     * this is the one destination the *server* needs to recognise: a trip to a gathering is
     * what lets the people who were invited see that somebody is on their way, and nothing
     * else may stand in for that consent.
     */
    Event
}

/**
 * Cirava's own idea of "where I am going". Every destination — saved place, provider
 * suggestion, tapped point, or a member's shared position — is normalised into this, so
 * the trip domain never depends on a provider's identity for a place (docs/adr/0043).
 *
 * [snapshotAt] exists because a [DestinationSource.Member] destination is a *position at
 * a moment*, not a fixed address: routing to where someone was twenty minutes ago is a
 * real hazard, so the age travels with the destination and the UI can say so. It is null
 * for the fixed sources.
 *
 * [toString] carries the label but never the coordinate, which redacts itself.
 */
data class NavigationDestination(
    val label: String,
    val coordinate: Coordinate,
    val source: DestinationSource,
    val address: String? = null,
    /** The saved place this came from, when it came from one — so "my Home" stays identifiable. */
    val placeId: String? = null,
    /** The member whose position this is, for [DestinationSource.Member]. */
    val member: AccountId? = null,
    /** When a member's position was captured. Null for a fixed destination. */
    val snapshotAt: Instant? = null,
    /**
     * The gathering this destination is the venue of, for [DestinationSource.Event]. Held as
     * the raw id rather than a `GatheringId` for the same reason [placeId] is: the trip domain
     * does not depend on the planner, the planner depends on it.
     */
    val gatheringId: String? = null
) {
    init {
        require(label.isNotBlank()) { "a destination must have something to call it" }
        require(label.length <= MAX_LABEL_LENGTH) { "label must be at most $MAX_LABEL_LENGTH characters" }
        require(address == null || (address.isNotBlank() && address.length <= MAX_ADDRESS_LENGTH)) {
            "address must be blank-free and at most $MAX_ADDRESS_LENGTH characters"
        }
        require((source == DestinationSource.Member) == (member != null)) { "a member destination names its member, and only that source does" }
        require(snapshotAt == null || source == DestinationSource.Member) { "only a member's position is a snapshot" }
        require((source == DestinationSource.Event) == (gatheringId != null)) {
            "an event destination names its gathering, and only that source does"
        }
    }

    /** True when this destination is a member position old enough that the person should be told. */
    fun isSnapshotStale(now: Instant, staleAfterSeconds: Long = 300): Boolean {
        val at = snapshotAt ?: return false
        return at.plusSeconds(staleAfterSeconds).isBefore(now)
    }

    override fun toString(): String = "NavigationDestination(label=$label, source=$source)"

    companion object {
        const val MAX_LABEL_LENGTH = 80
        const val MAX_ADDRESS_LENGTH = 200

        fun of(place: Place): NavigationDestination = NavigationDestination(
            label = place.name,
            coordinate = place.coordinate,
            source = DestinationSource.SavedPlace,
            address = place.address,
            placeId = place.id.value
        )

        /** A provider suggestion the person confirmed. The provider's id is not kept: the coordinate is the destination. */
        fun of(details: PlaceDetails): NavigationDestination = NavigationDestination(
            label = details.name,
            coordinate = details.coordinate,
            source = DestinationSource.ProviderPlace,
            address = details.formattedAddress
        )

        fun atPoint(coordinate: Coordinate, label: String = "Dropped point"): NavigationDestination =
            NavigationDestination(label = label, coordinate = coordinate, source = DestinationSource.MapPoint)

        /** A member's shared position, with the moment it was captured so its age can be shown. */
        fun ofMember(member: AccountId, coordinate: Coordinate, capturedAt: Instant, label: String = member.value): NavigationDestination =
            NavigationDestination(
                label = label,
                coordinate = coordinate,
                source = DestinationSource.Member,
                member = member,
                snapshotAt = capturedAt
            )
    }
}
