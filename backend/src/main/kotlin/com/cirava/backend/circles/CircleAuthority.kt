package com.cirava.backend.circles

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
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

    fun context(tx: Tx, circleId: UUID, subject: UUID, target: UUID?, now: Instant): AuthorizationContext? {
        val circle = CircleStore.getCircle(tx, circleId) ?: return null
        return AuthorizationContext(
            circle = circle,
            subjectMembership = CircleStore.getMembership(tx, circleId, subject),
            targetMembership = target?.let { CircleStore.getMembership(tx, circleId, it) },
            now = now,
            // Consent for ViewLocation: the target's live grant to the subject in this circle (docs/adr/0038).
            // Expiry is computed by the evaluator's GrantPolicy against `now`, never assumed from the row.
            locationGrant = target?.let { com.cirava.backend.location.LocationStore.findLatestGrant(tx, circleId, it, subject) }
        )
    }

    fun authorize(tx: Tx, subject: UUID, action: Action, resource: Resource, now: Instant): CircleOutcome<AuthorizationContext> {
        val circleId = resource.circleId?.let { runCatching { UUID.fromString(it.value) }.getOrNull() }
            ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        val target = (resource as? Resource.MemberResource)?.let { runCatching { UUID.fromString(it.accountId.value) }.getOrNull() }
        val context = context(tx, circleId, subject, target, now) ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        return when (val decision = PermissionEvaluator.evaluate(AccountId(subject.toString()), action, resource, context)) {
            is Decision.Allowed -> CircleOutcome.Ok(context)
            is Decision.Denied -> CircleOutcome.Err(CircleError.Denied(decision.reason))
        }
    }

    /** A read-side check with no error mapping: may the subject see this much of the circle? */
    fun allows(tx: Tx, subject: UUID, action: Action, resource: Resource, now: Instant): Boolean =
        authorize(tx, subject, action, resource, now) is CircleOutcome.Ok
}
