package com.cirava.app.data.circle

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.identity.AccountId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** Whether what the phone shows about circles is what the server currently says (docs/adr/0034). */
sealed interface CircleSyncState {
    /** Nothing has been fetched on this install yet. */
    data object NeverSynced : CircleSyncState
    data object Syncing : CircleSyncState
    data class Synced(val at: Instant) : CircleSyncState
    /** The last fetch failed; what is shown is what the server said at [lastSyncedAt], if ever. */
    data class Offline(val lastSyncedAt: Instant?) : CircleSyncState
    /** This build has no backend: circles live on this phone only, as in Phase 4. */
    data object LocalOnly : CircleSyncState
}

/**
 * The reactive circle store every feature reads, persisted under the Keystore so a
 * restart shows what the server last said rather than nothing (docs/adr/0034). With a
 * backend, [applyViews] replaces the account's circles with the server's answer and
 * turns unseen server history into local [CircleEvent]s, so the Phase 7 notification
 * pipeline fires for changes made on other phones. Without one, the Phase 4 services
 * write through the same interface and it is simply the persisted local store.
 *
 * Fail closed: a cache that cannot be read is dropped and re-synced, never half-used.
 */
/** Where the encrypted cache bytes live; the Keystore record file on a phone, memory in a JVM test. */
interface CircleCacheStore {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun clear()
}

class KeystoreCircleCacheStore(context: Context) : CircleCacheStore {
    private val record = KeystoreRecordFile(context, "circles", "cache.bin", "cirava.circles.cache.v1", "cirava.circles.cache.v1")
    override fun read(): ByteArray? = record.read()
    override fun write(bytes: ByteArray) = record.write(bytes)
    override fun clear() = record.clear()

}

@Singleton
class CachedCircleRepository(
    private val record: CircleCacheStore,
    private val scope: CoroutineScope
) : CircleRepository {

    @Inject
    constructor(@ApplicationContext context: Context, scope: CoroutineScope) : this(KeystoreCircleCacheStore(context), scope)

    private data class Store(
        val circles: Map<CircleId, Circle> = emptyMap(),
        val memberships: Map<Pair<CircleId, AccountId>, Membership> = emptyMap(),
        val invitations: Map<InvitationId, Invitation> = emptyMap(),
        val events: List<CircleEvent> = emptyList(),
        val seenEventIds: Set<String> = emptySet(),
        val lastSyncedAt: Instant? = null
    )

    private val store = MutableStateFlow(Store())
    private val mutex = Mutex()
    private var loaded = false

    private val syncFlow = MutableStateFlow<CircleSyncState>(CircleSyncState.NeverSynced)
    val syncState: StateFlow<CircleSyncState> = syncFlow.asStateFlow()

    private val eventStream = MutableSharedFlow<CircleEvent>(extraBufferCapacity = 64)
    override val events: Flow<CircleEvent> = eventStream.asSharedFlow()

    // ---- reads ------------------------------------------------------------------------------------------------

    /** Observation from a cold start: the disk copy is loaded in the background and the flow catches up. */
    private fun ensureLoaded() { if (!loaded) scope.launch { loadedStore() } }

    override fun observeCirclesFor(account: AccountId): Flow<List<Circle>> = store.also { ensureLoaded() }.map { s ->
        s.memberships.values.filter { it.accountId == account && !it.state.isTerminal }.mapNotNull { s.circles[it.circleId] }.sortedBy { it.createdAt }
    }.distinctUntilChanged()

    override fun observeCircle(id: CircleId): Flow<Circle?> = store.also { ensureLoaded() }.map { it.circles[id] }.distinctUntilChanged()

    override fun observeMemberships(circleId: CircleId): Flow<List<Membership>> =
        store.also { ensureLoaded() }.map { s -> s.memberships.values.filter { it.circleId == circleId }.sortedBy { it.since } }.distinctUntilChanged()

    override fun observeInvitations(circleId: CircleId): Flow<List<Invitation>> =
        store.also { ensureLoaded() }.map { s -> s.invitations.values.filter { it.circleId == circleId }.sortedBy { it.createdAt } }.distinctUntilChanged()

    override suspend fun getCircle(id: CircleId): Circle? = loadedStore().circles[id]
    override suspend fun getMembership(circleId: CircleId, account: AccountId): Membership? = loadedStore().memberships[circleId to account]
    override suspend fun getMemberships(circleId: CircleId): List<Membership> = loadedStore().memberships.values.filter { it.circleId == circleId }.sortedBy { it.since }
    override suspend fun getInvitation(id: InvitationId): Invitation? = loadedStore().invitations[id]
    override suspend fun findInvitationByToken(token: InvitationToken): Invitation? = loadedStore().invitations.values.firstOrNull { it.token == token }
    override suspend fun eventsFor(circleId: CircleId): List<CircleEvent> = loadedStore().events.filter { it.circleId == circleId }

    // ---- local writes (the Phase 4 services, and the cache's own bookkeeping) ------------------------------------

    override suspend fun saveCircle(circle: Circle) = write { it.copy(circles = it.circles + (circle.id to circle)) }
    override suspend fun saveMembership(membership: Membership) = write { it.copy(memberships = it.memberships + ((membership.circleId to membership.accountId) to membership)) }
    override suspend fun deleteMembership(circleId: CircleId, account: AccountId) = write { it.copy(memberships = it.memberships - (circleId to account)) }
    override suspend fun saveInvitation(invitation: Invitation) = write { it.copy(invitations = it.invitations + (invitation.id to invitation)) }

    override suspend fun appendEvent(event: CircleEvent) {
        write { it.copy(events = it.events + event) }
        eventStream.emit(event)
    }

    // ---- the server's word ----------------------------------------------------------------------------------------

    /** A server-side circle as the client will hold it: the domain rows plus the server's event ids. */
    class ServerView(
        val circle: Circle,
        val memberships: List<Membership>,
        /** Invitations without their tokens; a token this device created is kept from the cache. */
        val invitations: List<Invitation>,
        val events: List<Pair<String, CircleEvent>>
    )

    fun markSyncing() { syncFlow.value = CircleSyncState.Syncing }

    fun markOffline() { syncFlow.value = CircleSyncState.Offline(store.value.lastSyncedAt) }

    fun markLocalOnly() { syncFlow.value = CircleSyncState.LocalOnly }

    /**
     * Replaces everything the account can see with [views] and announces unseen server
     * events, oldest first, exactly once. Circles the server no longer lists for this
     * account (left, removed, dissolved, expired) drop out of the cache; a person who
     * was removed learns it through the event, which arrives in the final view the
     * server gives them, or through the circle simply being gone.
     */
    suspend fun applyViews(account: AccountId, views: List<ServerView>, now: Instant) {
        val fresh = mutableListOf<CircleEvent>()
        write { s ->
            val ids = views.map { it.circle.id }.toSet()
            val keptTokens = s.invitations.values.associate { it.id to it.token }
            // Everything this account could see is replaced by the server's list; anything else on the phone is untouched.
            val circles = s.circles.filterKeys { !visibleTo(s, it, account) } + views.associate { it.circle.id to it.circle }
            val memberships = s.memberships.filterKeys { (c, _) -> c !in ids && c in circles } + views.flatMap { v -> v.memberships.map { (it.circleId to it.accountId) to it } }
            val invitations = s.invitations.filterValues { it.circleId !in ids && it.circleId in circles } +
                views.flatMap { v -> v.invitations.map { inv -> inv.id to (keptTokens[inv.id]?.let { inv.copy(token = it) } ?: inv) } }
            val seen = s.seenEventIds.toMutableSet()
            views.flatMap { it.events }.forEach { (id, e) -> if (seen.add(id)) fresh += e }
            s.copy(
                circles = circles, memberships = memberships, invitations = invitations,
                events = s.events + fresh, seenEventIds = seen, lastSyncedAt = now
            )
        }
        fresh.forEach { eventStream.emit(it) }
        syncFlow.value = CircleSyncState.Synced(now)
    }

    /** One circle's fresh view after a mutation: same rules, one circle. */
    suspend fun applyView(account: AccountId, view: ServerView, now: Instant) {
        val fresh = mutableListOf<CircleEvent>()
        write { s ->
            val keptTokens = s.invitations.values.associate { it.id to it.token }
            val seen = s.seenEventIds.toMutableSet()
            view.events.forEach { (id, e) -> if (seen.add(id)) fresh += e }
            s.copy(
                circles = s.circles + (view.circle.id to view.circle),
                memberships = s.memberships.filterKeys { (c, _) -> c != view.circle.id } + view.memberships.associateBy { it.circleId to it.accountId },
                invitations = s.invitations.filterValues { it.circleId != view.circle.id } +
                    view.invitations.associate { inv -> inv.id to (keptTokens[inv.id]?.let { inv.copy(token = it) } ?: inv) },
                events = s.events + fresh, seenEventIds = seen
            )
        }
        fresh.forEach { eventStream.emit(it) }
    }

    /** Keeps a token this device was handed at creation, so the link can be shared again later. */
    suspend fun rememberToken(invitationId: InvitationId, token: InvitationToken) = write { s ->
        val inv = s.invitations[invitationId] ?: return@write s
        s.copy(invitations = s.invitations + (invitationId to inv.copy(token = token)))
    }

    /** Sign-out: nothing of another account's circles stays on this phone. */
    suspend fun clear() = mutex.withLock {
        store.value = Store()
        loaded = true
        syncFlow.value = CircleSyncState.NeverSynced
        withContext(Dispatchers.IO) { runCatching { record.clear() } }
    }

    val lastSyncedAt: Instant? get() = store.value.lastSyncedAt

    // ---- persistence ------------------------------------------------------------------------------------------------

    private fun visibleTo(s: Store, circleId: CircleId, account: AccountId): Boolean =
        s.memberships[circleId to account]?.let { !it.state.isTerminal } == true

    private suspend fun loadedStore(): Store = mutex.withLock { ensureLoadedLocked(); store.value }

    private suspend fun write(transform: (Store) -> Store) = mutex.withLock {
        ensureLoadedLocked()
        val next = transform(store.value)
        store.value = next
        withContext(Dispatchers.IO) {
            try {
                record.write(CircleCacheCodec.encode(CircleCache(next.circles.values.toList(), next.memberships.values.toList(), next.invitations.values.toList(), next.events, next.seenEventIds, next.lastSyncedAt)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: RecordFileException) {
                // Memory is authoritative for this process; the next successful write or sync repairs the file.
            } catch (_: IOException) {
                // Same.
            }
        }
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val cache = withContext(Dispatchers.IO) {
            try {
                record.read()?.let(CircleCacheCodec::decode)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                runCatching { record.clear() }
                null
            }
        } ?: return
        store.value = Store(
            circles = cache.circles.associateBy { it.id },
            memberships = cache.memberships.associateBy { it.circleId to it.accountId },
            invitations = cache.invitations.associateBy { it.id },
            events = cache.events,
            seenEventIds = cache.seenEventIds,
            lastSyncedAt = cache.lastSyncedAt
        )
    }

    private companion object {
        const val KEY_ALIAS = "cirava.circles.cache.v1"
        const val DIRECTORY = "circles"
        const val FILE_NAME = "cache.bin"
        const val ASSOCIATED_DATA = "cirava.circles.cache.v1"
    }
}
