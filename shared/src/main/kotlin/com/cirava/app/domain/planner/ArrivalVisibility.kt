package com.cirava.app.domain.planner

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.TripState
import java.time.Instant

/**
 * What a gathering can say about an attendee getting there.
 *
 * The distinctions here are the whole point. [NotSharing] and [Unavailable] are separate
 * from each other and from [NotStarted], because a product that collapses them tells
 * families things that are not true: that someone chose not to share when their phone
 * merely lost signal, or that they are not coming when they simply have not set off.
 *
 * **Nothing here implies lateness.** Cirava does not compute or display "late": a person
 * whose whereabouts are unknown is not thereby failing, and a family-safety product that
 * nags on incomplete data trains people to distrust it.
 */
enum class ArrivalState {
    /** No trip to this gathering has been started. The ordinary state before setting off. */
    NotStarted,

    /** A trip to this gathering is under way, and this viewer may see it. */
    EnRoute,

    /** The trip finished at the venue. */
    Arrived,

    /** The attendee has not shared this gathering with this circle. Their choice, and a complete answer. */
    NotSharing,

    /** They shared, but Cirava has nothing fresh enough to stand behind. A gap in knowledge, not in intent. */
    Unavailable
}

/**
 * One attendee's line on the gathering screen: who they are, what they said, and — only
 * where authorized — whether they are on their way.
 *
 * [eta] is present only when [state] is [ArrivalState.EnRoute]; every other state has
 * nothing honest to put there.
 */
data class AttendeeArrival(
    val accountId: AccountId,
    val rsvp: Rsvp,
    val state: ArrivalState,
    val eta: EtaSnapshot? = null
) {
    init {
        require(eta == null || state == ArrivalState.EnRoute) {
            "an ETA belongs to someone who is actually on their way"
        }
    }

    override fun toString(): String = "AttendeeArrival(rsvp=$rsvp, state=$state, eta=${eta != null})"
}

/**
 * Turns what the caller was *allowed* to fetch into what may be *shown*.
 *
 * Deliberately takes the authorization answer as a parameter rather than deciding it:
 * `PermissionEvaluator` owns that decision, and a second opinion here is how the two
 * drift apart. This function only makes sure that a refusal reads as
 * [ArrivalState.NotSharing] and a hole in the data reads as [ArrivalState.Unavailable],
 * rather than both silently becoming "not coming".
 */
object ArrivalVisibility {

    /**
     * @param authorized whether the viewer may see this attendee's progress to this
     *   gathering — the evaluator's `ViewGatheringArrival` answer, nothing inferred.
     * @param tripState the state of the attendee's trip to this gathering, if one exists.
     * @param eta the trip's latest ETA, if any.
     * @param etaFreshEnough whether that ETA is recent enough to show; a stale one is a
     *   gap, not a prediction.
     */
    fun resolve(
        accountId: AccountId,
        rsvp: Rsvp,
        authorized: Boolean,
        tripState: TripState?,
        eta: EtaSnapshot? = null,
        etaFreshEnough: Boolean = true
    ): AttendeeArrival {
        if (!authorized) return AttendeeArrival(accountId, rsvp, ArrivalState.NotSharing)
        return when {
            tripState == null -> AttendeeArrival(accountId, rsvp, ArrivalState.NotStarted)
            tripState == TripState.Completed -> AttendeeArrival(accountId, rsvp, ArrivalState.Arrived)
            // Cancelled, abandoned or failed: they are not on the way, and we will not guess why.
            tripState.isTerminal -> AttendeeArrival(accountId, rsvp, ArrivalState.NotStarted)
            eta == null || !etaFreshEnough -> AttendeeArrival(accountId, rsvp, ArrivalState.Unavailable)
            else -> AttendeeArrival(accountId, rsvp, ArrivalState.EnRoute, eta)
        }
    }
}
