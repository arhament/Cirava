package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.search.ProviderPlaceRef
import java.time.Instant

@JvmInline
value class PlaceId(val value: String)

/**
 * Who may see a place. Only [Private] exists in Phase 6: a place shared to a circle
 * needs the same consent and audit path as a shared location (ADR 0003, 0012), and
 * that path arrives with the backend. Circle membership never exposes a place.
 */
enum class PlaceScope {
    Private
}

/**
 * Where a place came from. Only sources with a real producer exist: picked on the map
 * or at the person's position by the owner, or chosen from a provider suggestion
 * (Phase 13, docs/adr/0042) — in which case [Place.providerRef] holds the provider's id
 * and the name, coordinate and address are the ones the person confirmed.
 */
enum class PlaceSource {
    UserCreated,
    GooglePlace
}

/**
 * What a place means to its owner. [Home], [School] and [Work] are singular — a person
 * has at most one of each ([PlaceRules]) — because later features (arrival alerts,
 * "on the way home", planning) need one answer, not a list. [Custom] is unbounded.
 */
enum class PlaceKind {
    Home,
    School,
    Work,
    Custom;

    /** At most one place of this kind per owner. */
    val isSingular: Boolean get() = this != Custom
}

/**
 * A meaningful location a person chose to keep: home, school, a relative's house.
 * Cirava's own entity — a discovery provider, when one exists, is only where the
 * suggestion came from.
 *
 * A place is sensitive by nature (it says where someone sleeps), so it is private
 * by default, stored only under Keystore protection, and never printed: [toString]
 * carries the name but not the coordinate, which redacts itself.
 */
data class Place(
    val id: PlaceId,
    val owner: AccountId,
    val scope: PlaceScope,
    val name: String,
    val coordinate: Coordinate,
    val address: String?,
    val source: PlaceSource,
    val createdAt: Instant,
    val updatedAt: Instant,
    val kind: PlaceKind = PlaceKind.Custom,
    val providerRef: ProviderPlaceRef? = null
) {
    init {
        require((source == PlaceSource.GooglePlace) == (providerRef != null)) { "a provider reference exists exactly for a provider-sourced place" }
        require(isValidName(name)) { "name must be 1..$MAX_NAME_LENGTH characters after trimming" }
        require(name == name.trim()) { "name must be trimmed" }
        require(address == null || (address.isNotBlank() && address.length <= MAX_ADDRESS_LENGTH)) {
            "address must be blank-free and at most $MAX_ADDRESS_LENGTH characters"
        }
        require(!updatedAt.isBefore(createdAt)) { "updatedAt cannot precede createdAt" }
    }

    companion object {
        const val MAX_NAME_LENGTH = 60
        const val MAX_ADDRESS_LENGTH = 200

        fun isValidName(name: String): Boolean {
            val trimmed = name.trim()
            return trimmed.isNotEmpty() && trimmed.length <= MAX_NAME_LENGTH
        }
    }
}

/**
 * Who may see a place. Pure, so the rule is the same on every surface: today a place
 * is visible to its owner and no one else. When circle scope arrives it is added here
 * — and nowhere else.
 */
object PlaceVisibility {
    fun canView(subject: AccountId, place: Place): Boolean = when (place.scope) {
        PlaceScope.Private -> place.owner == subject
    }

    fun canEdit(subject: AccountId, place: Place): Boolean = place.owner == subject
}

/**
 * The rules a saved place must satisfy beyond its own invariants. Pure, so every
 * surface (service, screens, tests) asks the same question.
 */
object PlaceRules {
    /** The place that already holds a singular [kind] for this owner, ignoring [excluding] (the place being edited). */
    fun holderOf(kind: PlaceKind, owned: List<Place>, excluding: PlaceId? = null): Place? =
        if (!kind.isSingular) null else owned.firstOrNull { it.kind == kind && it.id != excluding }

    fun label(kind: PlaceKind): String = when (kind) {
        PlaceKind.Home -> "Home"
        PlaceKind.School -> "School"
        PlaceKind.Work -> "Work"
        PlaceKind.Custom -> "Place"
    }
}
