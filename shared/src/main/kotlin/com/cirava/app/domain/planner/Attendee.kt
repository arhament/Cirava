package com.cirava.app.domain.planner

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * An invitee's answer.
 *
 * [Pending] is a real, stored value rather than the absence of a row, because "invited
 * and hasn't answered yet" and "not invited" are different facts and a UI that confuses
 * them will chase people who were never asked. Absence of an [Attendee] row means *not
 * invited*, and nothing else.
 */
enum class Rsvp {
    Pending,
    Going,
    Maybe,
    Declined;

    /** Whether this answer counts as intending to be there, for headcounts and arrival tracking. */
    val isAttending: Boolean get() = this == Going || this == Maybe

    val hasAnswered: Boolean get() = this != Pending
}

/**
 * One invited member of one gathering.
 *
 * Attendance and location sharing are **separate decisions** (PRODUCT.md): coming to a
 * wedding is not agreeing to broadcast the drive to it. That is why there is no sharing
 * flag here — sharing is a [GatheringShareGrant], made or withheld independently, and the
 * two are only ever combined by the authorization rule.
 */
data class Attendee(
    val gatheringId: GatheringId,
    val accountId: AccountId,
    val invitedAt: Instant,
    val rsvp: Rsvp = Rsvp.Pending,
    val respondedAt: Instant? = null
) {
    init {
        require((rsvp == Rsvp.Pending) == (respondedAt == null)) {
            "respondedAt accompanies an answer, and only an answer"
        }
        require(respondedAt == null || !respondedAt.isBefore(invitedAt)) {
            "an answer cannot precede the invitation"
        }
    }

    /**
     * Records an answer. Changing one's mind is ordinary and allowed — people do — so any
     * answer may follow any other; only the time of the latest one is kept, because a
     * history of somebody's hesitation is not Cirava's to store.
     */
    fun respond(answer: Rsvp, at: Instant): Attendee {
        require(answer != Rsvp.Pending) { "answering is not the same as being asked again" }
        return copy(rsvp = answer, respondedAt = at)
    }

    override fun toString(): String = "Attendee(gathering=${gatheringId.value}, rsvp=$rsvp)"
}

/**
 * The headcount a host sees. Computed, never stored, so it cannot disagree with the rows.
 *
 * Deliberately only counts. Who answered what is a separate, authorized read: a host
 * needs to know four are coming without every invitee learning who declined.
 */
data class RsvpSummary(
    val going: Int = 0,
    val maybe: Int = 0,
    val declined: Int = 0,
    val pending: Int = 0
) {
    val invited: Int get() = going + maybe + declined + pending

    /** Everyone who has said they intend to be there. */
    val attending: Int get() = going + maybe

    companion object {
        fun of(attendees: Collection<Attendee>): RsvpSummary {
            var going = 0
            var maybe = 0
            var declined = 0
            var pending = 0
            for (a in attendees) when (a.rsvp) {
                Rsvp.Going -> going++
                Rsvp.Maybe -> maybe++
                Rsvp.Declined -> declined++
                Rsvp.Pending -> pending++
            }
            return RsvpSummary(going, maybe, declined, pending)
        }
    }
}
