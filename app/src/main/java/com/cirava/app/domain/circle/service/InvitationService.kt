package com.cirava.app.domain.circle.service

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationRejection
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.InvitationTransitions
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.MembershipTransitions
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.inject.Inject

/**
 * Invitation lifecycle. Acceptance grants exactly one thing — a `Member` role
 * membership in that circle — and nothing else. Whether that membership starts
 * `Active` or `Pending` depends on whether the inviter chose the person (targeted) or
 * shared a link (anyone): a link-joiner is confirmed by someone who can invite.
 */
class InvitationService @Inject constructor(
    private val repository: CircleRepository,
    private val authorization: CircleAuthorization,
    private val clock: Clock
) {

    suspend fun create(
        actor: AccountId,
        circleId: CircleId,
        recipient: AccountId?,
        validFor: Duration = DEFAULT_VALIDITY
    ): CircleOutcome<Invitation> {
        if (validFor.isNegative || validFor.isZero || validFor > MAX_VALIDITY) {
            return CircleOutcome.Err(CircleError.InvalidInput("Invitation validity must be between 1 second and 30 days"))
        }
        val context = when (val auth = authorization.authorize(actor, Action.InviteMember, Resource.CircleResource(circleId))) {
            is CircleOutcome.Ok -> auth.value
            is CircleOutcome.Err -> return auth
        }
        if (recipient != null) {
            if (recipient == actor) return CircleOutcome.Err(CircleError.InvalidInput("You are already in this circle"))
            val existing = repository.getMembership(circleId, recipient)
            if (existing != null && !existing.state.isTerminal) {
                return CircleOutcome.Err(CircleError.InvalidInput("That person already has a place in this circle"))
            }
        }

        val now = clock.instant()
        val invitation = Invitation(
            id = InvitationId(UUID.randomUUID().toString()),
            circleId = context.circle!!.id,
            inviter = actor,
            recipient = recipient,
            token = InvitationToken.generate(),
            createdAt = now,
            expiresAt = now.plus(validFor),
            state = InvitationState.Pending
        )
        repository.saveInvitation(invitation)
        if (recipient != null) {
            repository.saveMembership(
                Membership(
                    circleId = circleId,
                    accountId = recipient,
                    role = Role.Member,
                    state = MembershipState.Invited,
                    since = now,
                    updatedAt = now
                )
            )
        }
        repository.appendEvent(CircleEvent.InvitationCreated(circleId, actor, now, invitation.id, recipient))
        return CircleOutcome.Ok(invitation)
    }

    suspend fun accept(actor: AccountId, token: InvitationToken): CircleOutcome<Membership> {
        val invitation = repository.findInvitationByToken(token)
            ?: return rejected(InvitationRejection.NotFound)
        val now = clock.instant()

        if (invitation.state != InvitationState.Pending) return rejected(InvitationRejection.NotPending)
        if (invitation.isExpiredAt(now)) {
            repository.saveInvitation(invitation.copy(state = InvitationState.Expired))
            return rejected(InvitationRejection.Expired)
        }
        if (invitation.uses >= invitation.maxUses) return rejected(InvitationRejection.Exhausted)
        if (invitation.recipient != null && invitation.recipient != actor) {
            return rejected(InvitationRejection.WrongRecipient)
        }
        val circle = repository.getCircle(invitation.circleId)
            ?: return CircleOutcome.Err(CircleError.CircleNotFound)
        if (!CircleLifecyclePolicy.isActive(circle, now)) return rejected(InvitationRejection.CircleNotActive)
        if (invitation.inviter == actor) return rejected(InvitationRejection.InviterCannotAccept)

        val existing = repository.getMembership(circle.id, actor)
        if (existing != null && existing.state != MembershipState.Invited && !existing.state.isTerminal) {
            return rejected(InvitationRejection.AlreadyMember)
        }

        val uses = invitation.uses + 1
        val nextState = if (uses >= invitation.maxUses) InvitationState.Accepted else InvitationState.Pending
        if (!InvitationTransitions.canTransition(invitation.state, nextState) && nextState != invitation.state) {
            return CircleOutcome.Err(CircleError.InvalidInvitationTransition(invitation.state, nextState))
        }
        repository.saveInvitation(invitation.copy(state = nextState, uses = uses))

        val membership = when {
            invitation.recipient != null -> {
                // Targeted: the inviter already chose this person. Invited → Pending → Active.
                val invited = existing ?: Membership(circle.id, actor, Role.Member, MembershipState.Invited, now, now)
                step(invited, MembershipState.Pending, now).let { step(it, MembershipState.Active, now) }
            }
            else -> {
                // Link: anyone could have followed it. Pending until confirmed.
                Membership(circle.id, actor, Role.Member, MembershipState.Pending, now, now)
            }
        } ?: return CircleOutcome.Err(CircleError.InvalidMembershipTransition(MembershipState.Invited, MembershipState.Active))

        repository.saveMembership(membership)
        repository.appendEvent(CircleEvent.InvitationAccepted(circle.id, actor, now, invitation.id, membership.state))
        return CircleOutcome.Ok(membership)
    }

    suspend fun decline(actor: AccountId, token: InvitationToken): CircleOutcome<Unit> {
        val invitation = repository.findInvitationByToken(token)
            ?: return rejected(InvitationRejection.NotFound)
        if (invitation.state != InvitationState.Pending) return rejected(InvitationRejection.NotPending)
        if (invitation.recipient != null && invitation.recipient != actor) {
            return rejected(InvitationRejection.WrongRecipient)
        }
        val now = clock.instant()
        repository.saveInvitation(invitation.copy(state = InvitationState.Declined))
        if (invitation.recipient != null) removeInvitedRecord(invitation.circleId, invitation.recipient)
        repository.appendEvent(CircleEvent.InvitationDeclined(invitation.circleId, actor, now, invitation.id))
        return CircleOutcome.Ok(Unit)
    }

    suspend fun revoke(actor: AccountId, invitationId: InvitationId): CircleOutcome<Unit> {
        val invitation = repository.getInvitation(invitationId)
            ?: return rejected(InvitationRejection.NotFound)
        val resource = Resource.InvitationResource(invitation.circleId, invitation.id, invitation.inviter)
        when (val auth = authorization.authorize(actor, Action.RevokeInvitation, resource)) {
            is CircleOutcome.Ok -> Unit
            is CircleOutcome.Err -> return auth
        }
        if (!InvitationTransitions.canTransition(invitation.state, InvitationState.Revoked)) {
            return CircleOutcome.Err(CircleError.InvalidInvitationTransition(invitation.state, InvitationState.Revoked))
        }
        val now = clock.instant()
        repository.saveInvitation(invitation.copy(state = InvitationState.Revoked))
        if (invitation.recipient != null) removeInvitedRecord(invitation.circleId, invitation.recipient)
        repository.appendEvent(CircleEvent.InvitationRevoked(invitation.circleId, actor, now, invitation.id))
        return CircleOutcome.Ok(Unit)
    }

    private suspend fun removeInvitedRecord(circleId: CircleId, account: AccountId) {
        val membership = repository.getMembership(circleId, account) ?: return
        if (membership.state == MembershipState.Invited) repository.deleteMembership(circleId, account)
    }

    private fun step(membership: Membership?, to: MembershipState, now: java.time.Instant): Membership? {
        if (membership == null) return null
        if (!MembershipTransitions.canTransition(membership.state, to)) return null
        return membership.copy(state = to, updatedAt = now)
    }

    private fun <T> rejected(reason: InvitationRejection): CircleOutcome<T> =
        CircleOutcome.Err(CircleError.InvitationRejected(reason))

    companion object {
        val DEFAULT_VALIDITY: Duration = Duration.ofDays(7)
        val MAX_VALIDITY: Duration = Duration.ofDays(30)
    }
}
