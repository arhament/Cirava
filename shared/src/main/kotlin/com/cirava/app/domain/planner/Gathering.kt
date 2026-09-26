package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@JvmInline
value class GatheringId(val value: String) {
    init {
        require(value.isNotBlank()) { "GatheringId must not be blank" }
    }
}

/**
 * When a gathering happens, in the zone it was *scheduled* in.
 *
 * The zone is stored, not inferred. A person who arranges Friday dinner at home and then
 * flies somewhere else has not moved the dinner: the device's zone is a rendering concern
 * and the event's own zone is the fact. Storing a local-time string instead would make
 * every comparison ambiguous, and storing only an [Instant] would lose what "7 pm" meant
 * to the person who typed it — which is exactly what an all-day event needs.
 */
data class TimeWindow(
    val startsAt: Instant,
    val endsAt: Instant?,
    val zone: ZoneId,
    val allDay: Boolean = false
) {
    init {
        require(endsAt == null || !endsAt.isBefore(startsAt)) { "a gathering cannot end before it starts" }
    }

    fun start(): ZonedDateTime = startsAt.atZone(zone)
    fun end(): ZonedDateTime? = endsAt?.atZone(zone)

    /** The local date the gathering falls on, which is the one a calendar draws it against. */
    fun localDate(): LocalDate = start().toLocalDate()

    fun duration(): Duration? = endsAt?.let { Duration.between(startsAt, it) }

    /**
     * Whether [now] falls inside the window. An open-ended gathering (no [endsAt]) is
     * treated as lasting [OPEN_ENDED_GRACE] — "drinks at 8" should stop claiming to be
     * happening at 4am, without pretending anyone said when it ended.
     */
    fun isHappeningAt(now: Instant): Boolean {
        if (now.isBefore(startsAt)) return false
        val end = endsAt ?: startsAt.plus(OPEN_ENDED_GRACE)
        return now.isBefore(end)
    }

    fun hasEndedBy(now: Instant): Boolean = !isHappeningAt(now) && !now.isBefore(startsAt)

    companion object {
        val OPEN_ENDED_GRACE: Duration = Duration.ofHours(3)
    }
}

/** Where a venue came from. Only sources with a real producer exist (docs/adr/0044). */
enum class VenueSource {
    /** One of the person's own saved places, copied at the moment of choosing. */
    SavedPlace,

    /** A provider suggestion the person confirmed (Places SDK, docs/adr/0042). */
    ProviderPlace,

    /** A point picked on the map. */
    MapPoint
}

/**
 * Where a gathering happens: a label, a coordinate and optionally an address.
 *
 * **This is the one thing the planner stores that a trip deliberately does not** — trips
 * hold no coordinate anywhere on the server (docs/adr/0043). The difference is not an
 * oversight and is argued in docs/adr/0044: a trip's geometry is one person's live
 * movement, whereas a venue is a fixed address the host deliberately invited people to,
 * and an attendee cannot be sent there by a server that refuses to hold it.
 *
 * What remains absent is everything else: no attendee positions, no routes, no polylines,
 * no arrival traces. A venue is the address on the invitation, and nothing more.
 *
 * It is a **copy**, not a reference. Saved places are private and device-local
 * (`PlaceScope.Private`), so the server has never seen one and cannot resolve a foreign
 * key to it; and a venue that changed because the host later renamed a saved place would
 * rewrite history the guests already read.
 */
data class Venue(
    val label: String,
    val coordinate: Coordinate,
    val address: String? = null,
    val source: VenueSource
) {
    init {
        require(label.isNotBlank() && label.length <= MAX_LABEL_LENGTH) {
            "a venue label is 1 to $MAX_LABEL_LENGTH characters"
        }
        require(address == null || address.length <= MAX_ADDRESS_LENGTH) { "venue address too long" }
    }

    /** The label is the host's own words and the coordinate is a location: neither belongs in a log. */
    override fun toString(): String = "Venue(source=$source, address=${address != null})"

    companion object {
        const val MAX_LABEL_LENGTH = 120
        const val MAX_ADDRESS_LENGTH = 240
    }
}

/**
 * Who in the circle may see the gathering at all.
 *
 * [Circle] is the ordinary case: everyone in the circle sees that it exists, whether or
 * not they were invited. [InvitedOnly] exists because a surprise party planned inside the
 * family circle must not appear on the guest of honour's calendar.
 */
enum class GatheringVisibility {
    Circle,
    InvitedOnly
}

/**
 * The only state a gathering durably *has*. Everything else a calendar wants to say —
 * upcoming, happening now, finished — is derived from [TimeWindow] against the clock by
 * [phaseAt], so it cannot drift from the times themselves.
 *
 * Cancellation is the exception, because it is a decision somebody made rather than a
 * consequence of time passing, and guests must be able to tell "called off" from "over".
 */
enum class GatheringLifecycle {
    Scheduled,
    Cancelled
}

/** What a gathering looks like right now: derived, never stored. */
enum class GatheringPhase {
    Upcoming,
    Happening,
    Finished,
    Cancelled
}

/**
 * One gathering: a circle's plan to be somewhere, at a time, with some of its members
 * (docs/adr/0044).
 *
 * Called a *gathering* rather than an event because `CiravaEvent` is already the
 * notification pipeline's event and `CircleEvent` the circle's domain event; and because
 * it is the product's own word for this (PRODUCT.md).
 *
 * The attendee set is deliberately **not** a field here. Attendance is a separate
 * aggregate with its own authorization ([Attendee], [Rsvp]): loading a gathering to show
 * it on a calendar must not require loading, or being allowed to see, who is coming.
 */
data class Gathering(
    val id: GatheringId,
    val circleId: CircleId,
    val host: AccountId,
    val title: String,
    val notes: String? = null,
    val window: TimeWindow,
    val venue: Venue? = null,
    val lifecycle: GatheringLifecycle = GatheringLifecycle.Scheduled,
    val visibility: GatheringVisibility = GatheringVisibility.Circle,
    val recurrence: Recurrence? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val cancelledAt: Instant? = null
) {
    init {
        require(title.isNotBlank() && title.length <= MAX_TITLE_LENGTH) {
            "a gathering title is 1 to $MAX_TITLE_LENGTH characters"
        }
        require(notes == null || notes.length <= MAX_NOTES_LENGTH) { "gathering notes too long" }
        require((lifecycle == GatheringLifecycle.Cancelled) == (cancelledAt != null)) {
            "cancelledAt accompanies Cancelled and nothing else"
        }
        require(!updatedAt.isBefore(createdAt)) { "a gathering cannot be updated before it was created" }
    }

    val isCancelled: Boolean get() = lifecycle == GatheringLifecycle.Cancelled

    /** What to show right now. Cancelled outranks everything: a called-off dinner is never "happening". */
    fun phaseAt(now: Instant): GatheringPhase = when {
        isCancelled -> GatheringPhase.Cancelled
        window.isHappeningAt(now) -> GatheringPhase.Happening
        window.hasEndedBy(now) -> GatheringPhase.Finished
        else -> GatheringPhase.Upcoming
    }

    /** How long until it starts; negative once it has. */
    fun startsIn(now: Instant): Duration = Duration.between(now, window.startsAt)

    /** Title and notes are the circle's own words, and a venue is a location. None of it belongs in a log. */
    override fun toString(): String =
        "Gathering(id=${id.value}, circleId=${circleId.value}, lifecycle=$lifecycle, venue=${venue != null}, recurring=${recurrence != null})"

    companion object {
        const val MAX_TITLE_LENGTH = 140
        const val MAX_NOTES_LENGTH = 2_000
    }
}
