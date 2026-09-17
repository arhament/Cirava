package com.cirava.app.domain.circle.service

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.MembershipTransitions
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import java.time.Clock
import java.util.UUID
import javax.inject.Inject

/** Circle lifecycle: create, rename, dissolve, and reconcile temporary expiry. */
class CircleService @Inject constructor(
    private val repository: CircleRepository,
    private val authorization: CircleAuthorization,
    private val clock: Clock
) {

    suspend fun create(
        actor: AccountId,
        displayName: String,
        kind: CircleKind
    ): CircleOutcome<Circle> {
        val name = displayName.trim()
        if (name.isBlank()) return CircleOutcome.Err(CircleError.InvalidInput("A circle needs a name"))
        if (name.length > Circle.MAX_NAME_LENGTH) {
            return CircleOutcome.Err(CircleError.InvalidInput("That name is too long"))
        }
        val now = clock.instant()
        if (kind is CircleKind.Temporary && !kind.expiresAt.isAfter(now)) {
            return CircleOutcome.Err(CircleError.InvalidInput("A temporary circle must end in the future"))
        }

        val circle = Circle(
            id = CircleId(UUID.randomUUID().toString()),
            displayName = name,
            kind = kind,
            createdBy = actor,
            createdAt = now
        )
        repository.saveCircle(circle)
        repository.saveMembership(
            Membership(
                circleId = circle.id,
                accountId = actor,
                role = Role.Owner,
                state = MembershipState.Active,
                since = now,
                updatedAt = now
            )
        )
        repository.appendEvent(CircleEvent.CircleCreated(circle.id, actor, now, kind))
        return CircleOutcome.Ok(circle)
    }

    suspend fun rename(actor: AccountId, circleId: CircleId, displayName: String): CircleOutcome<Circle> {
        val name = displayName.trim()
        if (name.isBlank()) return CircleOutcome.Err(CircleError.InvalidInput("A circle needs a name"))
        if (name.length > Circle.MAX_NAME_LENGTH) {
            return CircleOutcome.Err(CircleError.InvalidInput("That name is too long"))
        }
        val context = when (val auth = authorization.authorize(actor, Action.UpdateCircle, Resource.CircleResource(circleId))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val updated = context.circle!!.copy(displayName = name)
        repository.saveCircle(updated)
        repository.appendEvent(CircleEvent.CircleUpdated(circleId, actor, clock.instant()))
        return CircleOutcome.Ok(updated)
    }

    suspend fun dissolve(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> {
        val context = when (val auth = authorization.authorize(actor, Action.DissolveCircle, Resource.CircleResource(circleId))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val now = clock.instant()
        repository.saveCircle(context.circle!!.copy(lifecycle = CircleLifecycle.Dissolved))
        expireMemberships(circleId, now)
        repository.appendEvent(CircleEvent.CircleDissolved(circleId, actor, now))
        return CircleOutcome.Ok(Unit)
    }

    /**
     * Persists expiry that the lifecycle policy has already computed. Expiry is
     * *effective* the instant the clock passes `expiresAt` whether or not this runs —
     * the evaluator recomputes it — so this only records the fact and the events.
     */
    suspend fun reconcileExpiry(circleId: CircleId): CircleOutcome<Circle> {
        val circle = repository.getCircle(circleId) ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        val now = clock.instant()
        if (circle.lifecycle != CircleLifecycle.Active) return CircleOutcome.Ok(circle)
        if (CircleLifecyclePolicy.evaluate(circle, now) != CircleLifecycle.Expired) return CircleOutcome.Ok(circle)

        val expired = circle.copy(lifecycle = CircleLifecycle.Expired)
        repository.saveCircle(expired)
        expireMemberships(circleId, now)
        repository.appendEvent(CircleEvent.CircleExpired(circleId, now))
        return CircleOutcome.Ok(expired)
    }

    private suspend fun expireMemberships(circleId: CircleId, now: java.time.Instant) {
        repository.getMemberships(circleId)
            .filter { !it.state.isTerminal }
            .forEach { membership ->
                if (MembershipTransitions.canTransition(membership.state, MembershipState.Expired)) {
                    repository.saveMembership(membership.copy(state = MembershipState.Expired, updatedAt = now))
                    repository.appendEvent(CircleEvent.MembershipExpired(circleId, now, membership.accountId))
                }
            }
    }
}
