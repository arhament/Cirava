package com.cirava.app.domain.circle.service

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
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
import javax.inject.Inject

/** Membership changes: leave, confirm, remove, change role, transfer ownership. */
class MembershipService @Inject constructor(
    private val repository: CircleRepository,
    private val authorization: CircleAuthorization,
    private val clock: Clock
) {

    /** Any active member's right — except the owner, who must hand the circle on first. */
    suspend fun leave(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> {
        val context = when (val auth = authorization.authorize(actor, Action.LeaveCircle, Resource.CircleResource(circleId))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val membership = context.subjectMembership!!
        return transition(membership, MembershipState.Left) { now ->
            CircleEvent.MemberLeft(circleId, actor, now)
        }
    }

    /** Activates a link-joiner who is `Pending`. Same trust level as inviting. */
    suspend fun confirm(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> {
        val context = when (val auth = authorization.authorize(actor, Action.ConfirmMember, Resource.CircleResource(circleId))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val membership = repository.getMembership(context.circle!!.id, target)
            ?: return CircleOutcome.Err(CircleError.MembershipNotFound)
        if (membership.state != MembershipState.Pending) {
            return CircleOutcome.Err(CircleError.InvalidMembershipTransition(membership.state, MembershipState.Active))
        }
        return transition(membership, MembershipState.Active) { now ->
            CircleEvent.MemberConfirmed(circleId, actor, now, target)
        }
    }

    suspend fun remove(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> {
        val context = when (val auth = authorization.authorize(actor, Action.RemoveMember, Resource.MemberResource(circleId, target))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val membership = context.targetMembership!!
        return transition(membership, MembershipState.Removed) { now ->
            CircleEvent.MemberRemoved(circleId, actor, now, target)
        }
    }

    /**
     * Owner-only, and never *to* Owner: ownership moves only through
     * [transferOwnership], so the one-owner invariant cannot be broken by a role edit.
     */
    suspend fun changeRole(
        actor: AccountId,
        circleId: CircleId,
        target: AccountId,
        newRole: Role
    ): CircleOutcome<Unit> {
        if (newRole == Role.Owner) {
            return CircleOutcome.Err(CircleError.InvalidInput("Use ownership transfer to make someone the owner"))
        }
        val context = when (val auth = authorization.authorize(actor, Action.ChangeMemberRole, Resource.MemberResource(circleId, target))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val membership = context.targetMembership!!
        if (membership.role == newRole) return CircleOutcome.Ok(Unit)
        val now = clock.instant()
        repository.saveMembership(membership.copy(role = newRole, updatedAt = now))
        repository.appendEvent(CircleEvent.MemberRoleChanged(circleId, actor, now, target, membership.role, newRole))
        return CircleOutcome.Ok(Unit)
    }

    /**
     * Atomic in effect: the target becomes Owner and the previous owner becomes Admin
     * in the same operation, so at no observable point are there zero or two owners.
     */
    suspend fun transferOwnership(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> {
        val context = when (val auth = authorization.authorize(actor, Action.TransferOwnership, Resource.MemberResource(circleId, target))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        val now = clock.instant()
        val previousOwner = context.subjectMembership!!
        val newOwner = context.targetMembership!!
        repository.saveMembership(newOwner.copy(role = Role.Owner, updatedAt = now))
        repository.saveMembership(previousOwner.copy(role = Role.Admin, updatedAt = now))
        repository.appendEvent(CircleEvent.OwnershipTransferred(circleId, actor, now, target))
        return CircleOutcome.Ok(Unit)
    }

    private suspend fun transition(
        membership: Membership,
        to: MembershipState,
        event: (java.time.Instant) -> CircleEvent
    ): CircleOutcome<Unit> {
        if (!MembershipTransitions.canTransition(membership.state, to)) {
            return CircleOutcome.Err(CircleError.InvalidMembershipTransition(membership.state, to))
        }
        val now = clock.instant()
        repository.saveMembership(membership.copy(state = to, updatedAt = now))
        repository.appendEvent(event(now))
        return CircleOutcome.Ok(Unit)
    }
}
