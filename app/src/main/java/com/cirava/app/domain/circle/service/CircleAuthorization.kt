package com.cirava.app.domain.circle.service

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import java.time.Clock
import javax.inject.Inject

/**
 * Assembles an [AuthorizationContext] from the repository and clock, then asks the
 * evaluator. Every service mutation starts here, so no code path reaches the state
 * machine without a decision having been made — and the decision carries its reason
 * back to the caller.
 */
class CircleAuthorization @Inject constructor(
    private val repository: CircleRepository,
    private val clock: Clock
) {

    suspend fun authorize(
        subject: AccountId,
        action: Action,
        resource: Resource
    ): CircleOutcome<AuthorizationContext> {
        val circleId = resource.circleId ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        val circle = repository.getCircle(circleId)
            ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        val subjectMembership = repository.getMembership(circle.id, subject)
        val targetMembership = (resource as? Resource.MemberResource)
            ?.let { repository.getMembership(circle.id, it.accountId) }
        val context = AuthorizationContext(
            circle = circle,
            subjectMembership = subjectMembership,
            targetMembership = targetMembership,
            now = clock.instant()
        )
        return when (val decision = PermissionEvaluator.evaluate(subject, action, resource, context)) {
            is Decision.Allowed -> CircleOutcome.Ok(context)
            is Decision.Denied -> CircleOutcome.Err(CircleError.Denied(decision.reason))
        }
    }
}
