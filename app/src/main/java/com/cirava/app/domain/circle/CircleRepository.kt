package com.cirava.app.domain.circle

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow

/**
 * Storage boundary for circles, memberships, invitations and their events.
 *
 * The Phase 4 implementation is local and in-memory (`data/circle`). A remote
 * implementation with a local cache replaces it when a backend exists; nothing above
 * this interface changes.
 */
interface CircleRepository {

    /** Circles in which the account holds a non-terminal membership, including invitations. */
    fun observeCirclesFor(account: AccountId): Flow<List<Circle>>
    fun observeCircle(id: CircleId): Flow<Circle?>
    fun observeMemberships(circleId: CircleId): Flow<List<Membership>>
    fun observeInvitations(circleId: CircleId): Flow<List<Invitation>>

    suspend fun getCircle(id: CircleId): Circle?
    suspend fun saveCircle(circle: Circle)

    suspend fun getMembership(circleId: CircleId, account: AccountId): Membership?
    suspend fun getMemberships(circleId: CircleId): List<Membership>
    suspend fun saveMembership(membership: Membership)

    /** Only for an `Invited` record whose invitation was declined: nothing was ever joined. */
    suspend fun deleteMembership(circleId: CircleId, account: AccountId)

    suspend fun getInvitation(id: InvitationId): Invitation?
    suspend fun findInvitationByToken(token: InvitationToken): Invitation?
    suspend fun saveInvitation(invitation: Invitation)

    suspend fun appendEvent(event: CircleEvent)

    /** Every event as it is appended, for the notification pipeline. Hot; late subscribers see only what follows. */
    val events: Flow<CircleEvent>
    suspend fun eventsFor(circleId: CircleId): List<CircleEvent>
}
