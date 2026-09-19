package com.cirava.app.data.circle

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.InvitationToken
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The cache: codec round trips, fail-closed loading, server views replacing local state, events announced once. */
@OptIn(ExperimentalCoroutinesApi::class)
class CachedCircleRepositoryTest {

    private val now = Instant.parse("2026-09-19T10:00:00Z")
    private val me = AccountId("acct-me")
    private val other = AccountId("acct-other")
    private val circleId = CircleId("c-1")
    private val circle = Circle(circleId, "Family", CircleKind.Permanent, me, now.minusSeconds(3600))
    private fun membership(account: AccountId, role: Role = Role.Member, state: MembershipState = MembershipState.Active, circle: CircleId = circleId) =
        Membership(circle, account, role, state, now, now)
    private val token = InvitationToken.generate()
    private val invitation = Invitation(InvitationId("inv-1"), circleId, me, null, token, now, now.plusSeconds(86_400), InvitationState.Pending)

    private class MemoryStore(var bytes: ByteArray? = null, var failRead: Boolean = false) : CircleCacheStore {
        var cleared = 0
        override fun read(): ByteArray? { if (failRead) throw IllegalStateException("bad blob"); return bytes }
        override fun write(bytes: ByteArray) { this.bytes = bytes }
        override fun clear() { bytes = null; cleared++ }
    }

    @Test
    fun `the codec round-trips every field, including tokens and events`() {
        val cache = CircleCache(
            circles = listOf(circle, Circle(CircleId("c-2"), "Trip", CircleKind.Temporary(now.plusSeconds(600)), other, now, com.cirava.app.domain.circle.CircleLifecycle.Expired)),
            memberships = listOf(membership(me, Role.Owner), membership(other, state = MembershipState.Pending)),
            invitations = listOf(invitation, invitation.copy(id = InvitationId("inv-2"), recipient = other, token = InvitationToken.fromExposed(CircleCache.UNKNOWN_TOKEN), state = InvitationState.Accepted, uses = 1)),
            events = listOf(
                CircleEvent.CircleCreated(circleId, me, now, CircleKind.Permanent),
                CircleEvent.InvitationCreated(circleId, me, now, InvitationId("inv-1"), null),
                CircleEvent.InvitationAccepted(circleId, other, now, InvitationId("inv-1"), MembershipState.Pending),
                CircleEvent.MemberRoleChanged(circleId, me, now, other, Role.Member, Role.Admin),
                CircleEvent.OwnershipTransferred(circleId, me, now, other),
                CircleEvent.MembershipExpired(circleId, now, other),
                CircleEvent.CircleExpired(CircleId("c-2"), now),
                CircleEvent.MemberLeft(circleId, other, now)
            ),
            seenEventIds = setOf("e1", "e2"),
            lastSyncedAt = now
        )
        val decoded = CircleCacheCodec.decode(CircleCacheCodec.encode(cache))
        assertEquals(cache, decoded)
        assertEquals(token.expose(), decoded.invitations.first().token.expose())
    }

    @Test
    fun `grant events are local to the grant store and are not cached`() {
        val cache = CircleCache(listOf(circle), emptyList(), emptyList(), listOf(CircleEvent.LocationShareGranted(circleId, me, now, other, null), CircleEvent.MemberLeft(circleId, other, now)), emptySet(), null)
        val decoded = CircleCacheCodec.decode(CircleCacheCodec.encode(cache))
        assertEquals(listOf(CircleEvent.MemberLeft(circleId, other, now)), decoded.events)
    }

    @Test
    fun `malformed bytes are corrupt, never half a cache`() {
        val bytes = CircleCacheCodec.encode(CircleCache(listOf(circle), listOf(membership(me)), emptyList(), emptyList(), emptySet(), now))
        assertThrows(CircleCacheCorruptException::class.java) { CircleCacheCodec.decode(ByteArray(0)) }
        assertThrows(CircleCacheCorruptException::class.java) { CircleCacheCodec.decode(bytes.copyOf(bytes.size - 3)) }
        assertThrows(CircleCacheCorruptException::class.java) { CircleCacheCodec.decode(bytes + byteArrayOf(1)) }
        assertThrows(CircleCacheCorruptException::class.java) { CircleCacheCodec.decode(byteArrayOf(9) + bytes.drop(1).toByteArray()) }
    }

    @Test
    fun `a cache on disk is loaded, an unreadable one is dropped`() = runTest {
        val store = MemoryStore(CircleCacheCodec.encode(CircleCache(listOf(circle), listOf(membership(me, Role.Owner)), emptyList(), emptyList(), emptySet(), now)))
        val repo = CachedCircleRepository(store, backgroundScope)
        assertEquals(circle, repo.getCircle(circleId))
        assertEquals(now, repo.lastSyncedAt)

        val broken = MemoryStore(byteArrayOf(1, 2, 3))
        val repo2 = CachedCircleRepository(broken, backgroundScope)
        assertNull(repo2.getCircle(circleId))
        assertEquals(1, broken.cleared)
        val throwing = MemoryStore(failRead = true)
        assertNull(CachedCircleRepository(throwing, backgroundScope).getCircle(circleId))
        assertEquals(1, throwing.cleared)
    }

    @Test
    fun `applying server views replaces what the account sees and persists it`() = runTest {
        val store = MemoryStore()
        val repo = CachedCircleRepository(store, backgroundScope)
        // A local circle the server no longer lists for this account disappears; the server's replaces it.
        repo.saveCircle(Circle(CircleId("gone"), "Old", CircleKind.Permanent, me, now))
        repo.saveMembership(membership(me, Role.Owner, circle = CircleId("gone")))

        val view = CachedCircleRepository.ServerView(circle, listOf(membership(me, Role.Owner), membership(other, state = MembershipState.Pending)), listOf(invitation.copy(token = InvitationToken.fromExposed(CircleCache.UNKNOWN_TOKEN))), listOf("e1" to CircleEvent.CircleCreated(circleId, me, now, CircleKind.Permanent)))
        repo.applyViews(me, listOf(view), now)

        assertEquals(listOf(circle), repo.observeCirclesFor(me).first())
        assertNull(repo.getCircle(CircleId("gone")))
        assertEquals(2, repo.getMemberships(circleId).size)
        assertEquals(CircleSyncState.Synced(now), repo.syncState.value)
        val reloaded = CachedCircleRepository(store, backgroundScope)
        assertEquals(circle, reloaded.getCircle(circleId))
        assertEquals(listOf("e1"), CircleCacheCodec.decode(store.bytes!!).seenEventIds.toList())
    }

    @Test
    fun `server events are announced exactly once and tokens this device created survive a sync`() = runTest(StandardTestDispatcher()) {
        val repo = CachedCircleRepository(MemoryStore(), backgroundScope)
        val seen = mutableListOf<CircleEvent>()
        backgroundScope.launch { repo.events.toList(seen) }
        testScheduler.runCurrent()

        repo.saveInvitation(invitation) // created here: the token is known
        val created = "e1" to CircleEvent.CircleCreated(circleId, me, now, CircleKind.Permanent)
        val invited = "e2" to CircleEvent.InvitationCreated(circleId, me, now, InvitationId("inv-1"), null)
        val stripped = invitation.copy(token = InvitationToken.fromExposed(CircleCache.UNKNOWN_TOKEN))
        repo.applyViews(me, listOf(CachedCircleRepository.ServerView(circle, listOf(membership(me, Role.Owner)), listOf(stripped), listOf(created))), now)
        repo.applyViews(me, listOf(CachedCircleRepository.ServerView(circle, listOf(membership(me, Role.Owner)), listOf(stripped), listOf(created, invited))), now.plusSeconds(60))
        repo.applyView(me, CachedCircleRepository.ServerView(circle, listOf(membership(me, Role.Owner)), listOf(stripped), listOf(created, invited)), now.plusSeconds(120))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(created.second, invited.second), seen)
        assertEquals(token.expose(), repo.getInvitation(InvitationId("inv-1"))!!.token.expose())
        assertEquals(invitation, repo.findInvitationByToken(token))
    }

    @Test
    fun `clear wipes memory and disk and resets the sync state`() = runTest {
        val store = MemoryStore()
        val repo = CachedCircleRepository(store, backgroundScope)
        repo.applyViews(me, listOf(CachedCircleRepository.ServerView(circle, listOf(membership(me, Role.Owner)), emptyList(), emptyList())), now)
        repo.clear()
        assertTrue(repo.observeCirclesFor(me).first().isEmpty())
        assertNull(store.bytes)
        assertEquals(CircleSyncState.NeverSynced, repo.syncState.value)
        repo.markOffline()
        assertEquals(CircleSyncState.Offline(null), repo.syncState.value)
    }
}
