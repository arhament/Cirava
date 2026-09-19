package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId

/**
 * Every change a person can make to circles, as the screens ask for them. Two
 * implementations: the Phase 4 services writing the local store (no backend), and the
 * backend commands that ask the server and cache its answer (docs/adr/0034). The
 * screens cannot tell them apart except through `CircleSyncState`.
 */
interface CircleCommands {
    suspend fun create(actor: AccountId, displayName: String, kind: CircleKind): CircleOutcome<Circle>
    suspend fun rename(actor: AccountId, circleId: CircleId, displayName: String): CircleOutcome<Circle>
    suspend fun dissolve(actor: AccountId, circleId: CircleId): CircleOutcome<Unit>
    suspend fun leave(actor: AccountId, circleId: CircleId): CircleOutcome<Unit>
    suspend fun confirm(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit>
    suspend fun remove(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit>
    suspend fun changeRole(actor: AccountId, circleId: CircleId, target: AccountId, role: Role): CircleOutcome<Unit>
    suspend fun transferOwnership(actor: AccountId, circleId: CircleId, target: AccountId): CircleOutcome<Unit>
    suspend fun createInvitationLink(actor: AccountId, circleId: CircleId): CircleOutcome<Invitation>
    suspend fun revokeInvitation(actor: AccountId, invitationId: InvitationId): CircleOutcome<Unit>
    /** Redeems a link or token the person was given. */
    suspend fun join(actor: AccountId, token: InvitationToken): CircleOutcome<Membership>
    /** Records a temporary circle's expiry if it has passed; a no-op otherwise. */
    suspend fun reconcileExpiry(circleId: CircleId): CircleOutcome<Circle>
}
