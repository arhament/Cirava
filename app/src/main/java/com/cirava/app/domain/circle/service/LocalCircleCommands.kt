package com.cirava.app.domain.circle.service

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleCommands
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import javax.inject.Inject

/** The Phase 4 services behind the commands interface: local decisions, local store, no server. */
class LocalCircleCommands @Inject constructor(
    private val circles: CircleService,
    private val memberships: MembershipService,
    private val invitations: InvitationService
) : CircleCommands {
    override suspend fun create(actor: AccountId, displayName: String, kind: CircleKind): CircleOutcome<Circle> = circles.create(actor, displayName, kind)
    override suspend fun rename(actor: AccountId, circleId: CircleId, displayName: String): CircleOutcome<Circle> = circles.rename(actor, circleId, displayName)
    override suspend fun dissolve(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> = circles.dissolve(actor, circleId)
    override suspend fun leave(actor: AccountId, circleId: CircleId): CircleOutcome<Unit> = memberships.leave(actor, circleId)
    override suspend fun confirm(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> = memberships.confirm(actor, circleId, target)
    override suspend fun remove(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> = memberships.remove(actor, circleId, target)
    override suspend fun changeRole(actor: AccountId, circleId: CircleId, target: AccountId, role: Role): CircleOutcome<Unit> = memberships.changeRole(actor, circleId, target, role)
    override suspend fun transferOwnership(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit> = memberships.transferOwnership(actor, circleId, target)
    override suspend fun createInvitationLink(actor: AccountId, circleId: CircleId): CircleOutcome<Invitation> = invitations.create(actor, circleId, recipient = null)
    override suspend fun revokeInvitation(actor: AccountId, invitationId: InvitationId): CircleOutcome<Unit> = invitations.revoke(actor, invitationId)
    override suspend fun join(actor: AccountId, token: InvitationToken): CircleOutcome<Membership> = invitations.accept(actor, token)
    override suspend fun reconcileExpiry(circleId: CircleId): CircleOutcome<Circle> = circles.reconcileExpiry(circleId)
}
