package com.cirava.backend.circles

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.messaging.ConversationStore
import com.cirava.backend.persistence.Tx
import java.time.Instant
import java.util.UUID

/**
 * The server's authorization step (docs/adr/0031, 0034): the same `PermissionEvaluator`
 * the app runs, fed a context built from database rows inside the mutation's own
 * transaction. There is no second rule set; a decision the app made optimistically is
 * re-made here over authoritative state, and the server's answer is final.
 */
object CircleAuthority {

    fun context(
        tx: Tx,
        circleId: UUID,
        subject: UUID,
        target: UUID?,
        now: Instant,
        trip: UUID? = null,
        gathering: UUID? = null
    ): AuthorizationContext? {
        val circle = CircleStore.getCircle(tx, circleId) ?: return null
        return AuthorizationContext(
            circle = circle,
            subjectMembership = CircleStore.getMembership(tx, circleId, subject),
            targetMembership = target?.let { CircleStore.getMembership(tx, circleId, it) },
            now = now,
            // Consent for ViewLocation: the target's live grant to the subject in this circle (docs/adr/0038).
            // Expiry is computed by the evaluator's GrantPolicy against `now`, never assumed from the row.
            locationGrant = target?.let { com.cirava.backend.location.LocationStore.findLatestGrant(tx, circleId, it, subject) },
            // Consent for ViewTrip: this circle's share of *this* trip (docs/adr/0043). Fetched by trip
            // id, and the evaluator checks the id again against the resource, so a wrong lookup here is
            // a denial rather than someone else's journey.
            tripGrant = trip?.let { com.cirava.backend.trips.TripStore.findShare(tx, it, circleId) },
            // The planner's facts (docs/adr/0044): the gathering being acted on, the *subject's own*
            // invitation to it — absence of which means they were not invited — and, where the
            // question is about somebody else arriving, that person's share of this gathering.
            gathering = gathering?.let { com.cirava.backend.planner.PlannerStore.getGathering(tx, it) },
            attendee = gathering?.let { com.cirava.backend.planner.PlannerStore.attendee(tx, it, subject) },
            gatheringGrant = gathering?.let { g ->
                target?.let { com.cirava.backend.planner.PlannerStore.findShare(tx, g, it) }
            }
        )
    }

    /**
     * The context a messaging decision is made in (docs/adr/0045).
     *
     * Separate from [context] because a **direct** conversation has no circle at all, and [context]
     * begins by loading one: a rule about two people who happen to share a circle must not be
     * unable to run because the circle was dissolved, and must not be answerable by that circle's
     * roles either. So the conversation and the subject's own membership of it are loaded here, and
     * the circle is loaded only when the conversation is a circle's.
     *
     * Returns null when the conversation does not exist, which the caller reports as absent rather
     * than forbidden — a 403 on a conversation id still confirms that the conversation exists.
     */
    fun conversationContext(tx: Tx, conversationId: UUID, subject: UUID, now: Instant): AuthorizationContext? {
        val conversation = ConversationStore.get(tx, conversationId) ?: return null
        val circleId = conversation.circleId?.let { runCatching { UUID.fromString(it.value) }.getOrNull() }
        return AuthorizationContext(
            circle = circleId?.let { CircleStore.getCircle(tx, it) },
            subjectMembership = circleId?.let { CircleStore.getMembership(tx, it, subject) },
            now = now,
            conversation = conversation,
            conversationMembership = ConversationStore.member(tx, conversationId, subject)?.membership
        )
    }

    fun authorize(tx: Tx, subject: UUID, action: Action, resource: Resource, now: Instant): CircleOutcome<AuthorizationContext> {
        val circleId = resource.circleId?.let { runCatching { UUID.fromString(it.value) }.getOrNull() }
            ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        // A trip resource names its traveller and its trip; both are needed before the rule can be asked.
        val target = when (resource) {
            is Resource.MemberResource -> resource.accountId.value
            is Resource.TripResource -> resource.traveller.value
            is Resource.GatheringAttendeeResource -> resource.attendee.value
            else -> null
        }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val trip = (resource as? Resource.TripResource)?.let { runCatching { UUID.fromString(it.tripId.value) }.getOrNull() }
        val gathering = when (resource) {
            is Resource.GatheringResource -> resource.gatheringId.value
            is Resource.GatheringAttendeeResource -> resource.gatheringId.value
            else -> null
        }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val context = context(tx, circleId, subject, target, now, trip, gathering)
            ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        return when (val decision = PermissionEvaluator.evaluate(AccountId(subject.toString()), action, resource, context)) {
            is Decision.Allowed -> CircleOutcome.Ok(context)
            is Decision.Denied -> CircleOutcome.Err(CircleError.Denied(decision.reason))
        }
    }

    /** A read-side check with no error mapping: may the subject see this much of the circle? */
    fun allows(tx: Tx, subject: UUID, action: Action, resource: Resource, now: Instant): Boolean =
        authorize(tx, subject, action, resource, now) is CircleOutcome.Ok
}
