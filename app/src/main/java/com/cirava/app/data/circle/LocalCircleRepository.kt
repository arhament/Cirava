package com.cirava.app.data.circle

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory, process-lifetime circle storage.
 *
 * This is **local behaviour, not production persistence**: nothing survives process
 * death, and nothing is shared between devices. It exists so the domain, services and
 * UI have a real, reactive store to run against until a backend and a local cache
 * replace it (Phase 4b). Every write is a whole-state update behind a mutex, so readers
 * never observe a half-applied change.
 */
@Singleton
class LocalCircleRepository @Inject constructor() : CircleRepository {

    private data class Store(
        val circles: Map<CircleId, Circle> = emptyMap(),
        val memberships: Map<Pair<CircleId, AccountId>, Membership> = emptyMap(),
        val invitations: Map<InvitationId, Invitation> = emptyMap(),
        val events: List<CircleEvent> = emptyList()
    )

    private val store = MutableStateFlow(Store())
    private val mutex = Mutex()

    override fun observeCirclesFor(account: AccountId): Flow<List<Circle>> =
        store.map { s ->
            s.memberships.values
                .filter { it.accountId == account && !it.state.isTerminal }
                .mapNotNull { s.circles[it.circleId] }
                .sortedBy { it.createdAt }
        }.distinctUntilChanged()

    override fun observeCircle(id: CircleId): Flow<Circle?> =
        store.map { it.circles[id] }.distinctUntilChanged()

    override fun observeMemberships(circleId: CircleId): Flow<List<Membership>> =
        store.map { s ->
            s.memberships.values.filter { it.circleId == circleId }.sortedBy { it.since }
        }.distinctUntilChanged()

    override fun observeInvitations(circleId: CircleId): Flow<List<Invitation>> =
        store.map { s ->
            s.invitations.values.filter { it.circleId == circleId }.sortedBy { it.createdAt }
        }.distinctUntilChanged()

    override suspend fun getCircle(id: CircleId): Circle? = store.value.circles[id]

    override suspend fun saveCircle(circle: Circle) = write { it.copy(circles = it.circles + (circle.id to circle)) }

    override suspend fun getMembership(circleId: CircleId, account: AccountId): Membership? =
        store.value.memberships[circleId to account]

    override suspend fun getMemberships(circleId: CircleId): List<Membership> =
        store.value.memberships.values.filter { it.circleId == circleId }.sortedBy { it.since }

    override suspend fun saveMembership(membership: Membership) = write {
        it.copy(memberships = it.memberships + ((membership.circleId to membership.accountId) to membership))
    }

    override suspend fun deleteMembership(circleId: CircleId, account: AccountId) = write {
        it.copy(memberships = it.memberships - (circleId to account))
    }

    override suspend fun getInvitation(id: InvitationId): Invitation? = store.value.invitations[id]

    override suspend fun findInvitationByToken(token: InvitationToken): Invitation? =
        store.value.invitations.values.firstOrNull { it.token == token }

    override suspend fun saveInvitation(invitation: Invitation) = write {
        it.copy(invitations = it.invitations + (invitation.id to invitation))
    }

    private val eventStream = MutableSharedFlow<CircleEvent>(extraBufferCapacity = 64)
    override val events: Flow<CircleEvent> = eventStream.asSharedFlow()

    override suspend fun appendEvent(event: CircleEvent) {
        write { it.copy(events = it.events + event) }
        eventStream.emit(event)
    }

    override suspend fun eventsFor(circleId: CircleId): List<CircleEvent> =
        store.value.events.filter { it.circleId == circleId }

    private suspend fun write(transform: (Store) -> Store) = mutex.withLock { store.update(transform) }
}
