package com.cirava.app.domain.messaging

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.testing.FakeMessagingSyncGateway
import com.cirava.app.testing.MemoryMessagingRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional

/**
 * The service over the real circle services, the in-memory store and (where a test
 * says so) the deterministic gateway double (docs/adr/0027–0030).
 *
 * Every account has its own *phone*: its own store and service, bound to it alone —
 * exactly as in life. Nothing crosses between phones except through [Phone.receive],
 * which plays the backend's one job of carrying a change to another phone. A test
 * that wants another person's view asks that person's phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessagingServiceTest {

    private val start = Instant.parse("2026-09-17T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val ali = AccountId("acct_ali")
    private val zed = AccountId("acct_zed")

    private class Identity(initial: SessionState) : IdentityRepository {
        val state = MutableStateFlow(initial)
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private fun session(account: AccountId) = Session(account, DeviceId("d"), AuthenticationMethod.Passkey, start, start.plusSeconds(3600))

    private inner class Phone(val account: AccountId, scope: CoroutineScope, circles: LocalCircleRepository, gateway: FakeMessagingSyncGateway?, initial: SessionState) {
        val identity = Identity(initial)
        val store = MemoryMessagingRepository()
        val service = MessagingService(
            store, circles, identity, Optional.ofNullable(gateway), Optional.empty(),
            MessagePolicy.InitialDefaults, RetryPolicy(maxAttempts = 3), clock, scope
        ).also { it.start() }
        val events get() = store.appended
        private var seq = 1000L

        /** A change from another phone, as the backend would hand it over. */
        suspend fun receive(conversation: ConversationId, sender: AccountId, body: String, at: Instant = now, id: String = "r$seq"): MessageId {
            val messageId = MessageId(id)
            service.ingest(RemoteBatch(listOf(RemoteChange.NewMessage(conversation, seq++, at, messageId, OperationId("op-$id"), sender, body)), null))
            return messageId
        }
    }

    private inner class World(private val scope: CoroutineScope, private val scheduler: TestCoroutineScheduler, private val gateway: FakeMessagingSyncGateway?, private val initial: SessionState) {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        private val phones = mutableMapOf<AccountId, Phone>()

        /** A phone's store binds on its session collector, so a new phone is only ready once the scheduler has run it. */
        fun phone(account: AccountId): Phone = phones[account] ?: Phone(
            account, scope, repo, if (account == me) gateway else null, if (account == me) initial else SessionState.Authenticated(session(account))
        ).also { phones[account] = it; scheduler.advanceUntilIdle() }

        val mine get() = phone(me)
        val service get() = mine.service
        val store get() = mine.store
        val identity get() = mine.identity
        val events get() = mine.events

        suspend fun circleOwnedBy(owner: AccountId, others: List<AccountId> = emptyList(), name: String = "Family"): Circle {
            val c = circles.create(owner, name, CircleKind.Permanent).getOrNull()!!
            others.forEach { who -> join(c, owner, who) }
            return c
        }

        suspend fun join(c: Circle, inviter: AccountId, who: AccountId) {
            val inv = invitations.create(inviter, c.id, recipient = who).getOrNull()!!
            assertTrue(invitations.accept(who, inv.token).isOk)
        }

        suspend fun receive(conversation: ConversationId, sender: AccountId, body: String, at: Instant = now): MessageId = mine.receive(conversation, sender, body, at)
        suspend fun sent(c: ConversationId, body: String): Message = (service.send(me, c, body).getOrNull() as SendResult.AwaitingRemote).message
    }

    private fun world(gateway: FakeMessagingSyncGateway? = null, initial: SessionState = SessionState.Authenticated(session(me)), block: suspend TestScope.(World) -> Unit) = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val w = World(scope, testScheduler, gateway, initial)
        w.mine
        try { block(w) } finally { scope.cancel() }
    }

    private fun tick(seconds: Long = 1) { now = now.plusSeconds(seconds) }

    // ---- circle conversations: creation, reconciliation, history --------------------------------

    @Test
    fun `a circle has one conversation on this phone, created on first use, with every active member in from that moment`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara, ali))
        val c1 = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val c2 = w.service.openCircleConversation(me, family.id).getOrNull()!!
        assertEquals(c1.id, c2.id)
        assertEquals(1, w.store.getIndex().conversations.size)
        assertEquals(family.id, w.store.getIndex().circleIndex.keys.single())
        val memberships = w.store.getIndex().membershipsOf(c1.id)
        assertEquals(setOf(me, sara, ali), memberships.map { it.accountId }.toSet())
        assertTrue(memberships.all { it.state == ConversationMembershipState.Active && it.joinedAt == start })
        assertEquals(1, w.events.count { it is MessagingEvent.ConversationCreated })
        // Somebody else asking this phone gets nothing: it answers only for its owner.
        assertEquals(MessagingError.NotSignedIn, w.service.openCircleConversation(sara, family.id).errorOrNull())
        assertNull(w.service.conversation(sara, c1.id))
        // Not a member of the circle: no conversation, no index entry.
        val work = w.circleOwnedBy(sara, name = "Work")
        assertEquals(MessagingError.Denied(DenialReason.NotAMember), w.service.openCircleConversation(me, work.id).errorOrNull())
    }

    @Test
    fun `join-forward - a later member is in from the reconciliation that first sees them, never earlier, and their phone refuses older messages`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.sent(c.id, "before Ali")
        tick(60)
        w.join(family, me, ali)
        // On my phone, Ali's interval starts at the reconciliation that first sees Ali: this read.
        w.service.conversation(me, c.id)
        assertEquals(now, w.store.getIndex().membership(c.id, ali)!!.joinedAt)
        // On Ali's phone: the conversation is opened after joining, and the backend's older message is refused at the boundary.
        val aliPhone = w.phone(ali)
        val aliConv = aliPhone.service.openCircleConversation(ali, family.id).getOrNull()!!
        assertEquals(now, aliPhone.store.getIndex().membership(aliConv.id, ali)!!.joinedAt)
        aliPhone.receive(aliConv.id, me, "before Ali", at = start)
        assertTrue(aliPhone.service.conversation(ali, aliConv.id)!!.messages.isEmpty())
        tick(60)
        aliPhone.receive(aliConv.id, me, "after Ali")
        assertEquals(listOf("after Ali"), aliPhone.service.conversation(ali, aliConv.id)!!.messages.map { it.body })
        val aliList = aliPhone.service.conversationsFor(ali).summaries.single()
        assertEquals("after Ali", aliList.lastMessage!!.body)
        assertEquals(1, aliList.unread)
        // joinedAt is never backdated by a later reconciliation, on either phone.
        tick(600)
        w.service.conversationsFor(me); aliPhone.service.conversationsFor(ali)
        assertEquals(start.plusSeconds(60), w.store.getIndex().membership(c.id, ali)!!.joinedAt)
        assertEquals(start.plusSeconds(60), aliPhone.store.getIndex().membership(aliConv.id, ali)!!.joinedAt)
    }

    @Test
    fun `a circle change reconciles every conversation at once, without waiting for a read`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara, ali))
        val aliPhone = w.phone(ali)
        val c = aliPhone.service.openCircleConversation(ali, family.id).getOrNull()!!
        aliPhone.receive(c.id, me, "hello all")
        val revisionBefore = aliPhone.store.revision.value
        tick(10)
        assertTrue(w.members.remove(me, family.id, ali).isOk)
        advanceUntilIdle()
        // No read happened on Ali's phone; the circle event alone ended the membership, purged the cache and moved the revision.
        assertEquals(ConversationMembershipState.Removed, aliPhone.store.getIndex().membership(c.id, ali)!!.state)
        assertNull(aliPhone.store.storedRecord(c.id))
        assertTrue(aliPhone.store.revision.value > revisionBefore)
        // A circle event that changes nothing for messaging moves nothing.
        val settled = aliPhone.store.revision.value
        w.circles.rename(me, family.id, "Us")
        advanceUntilIdle()
        assertEquals(settled, aliPhone.store.revision.value)
    }

    @Test
    fun `a removed member loses the conversation at once on their own phone, their cache is purged, and a rejoin is a new interval`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara, ali))
        val myConv = w.service.openCircleConversation(me, family.id).getOrNull()!!
        assertEquals(ConversationMembershipState.Active, w.store.getIndex().membership(myConv.id, ali)!!.state)
        val aliPhone = w.phone(ali)
        val c = aliPhone.service.openCircleConversation(ali, family.id).getOrNull()!!
        aliPhone.receive(c.id, me, "hello all")
        aliPhone.service.saveDraft(ali, c.id, "typing")
        assertEquals(1, aliPhone.service.conversation(ali, c.id)!!.messages.size)

        tick(10)
        assertTrue(w.members.remove(me, family.id, ali).isOk)
        // Denied on the next read, whatever the cache still held; and the cache is gone.
        assertNull(aliPhone.service.conversation(ali, c.id))
        assertEquals(Decision.Denied(DenialReason.ConversationMembershipEnded), aliPhone.service.authorizeView(ali, c.id))
        assertTrue(aliPhone.service.conversationsFor(ali).summaries.isEmpty())
        assertNull("the removed owner's cache of the conversation is purged", aliPhone.store.storedRecord(c.id))
        assertNull(aliPhone.store.getIndex().draft(c.id))
        val ended = aliPhone.store.getIndex().membership(c.id, ali)!!
        assertEquals(ConversationMembershipState.Removed, ended.state)
        assertEquals(now, ended.leftAt)
        assertEquals(MessagingError.Denied(DenialReason.ConversationMembershipEnded), aliPhone.service.send(ali, c.id, "still here?").errorOrNull())
        // Nothing from the backend gets in either.
        aliPhone.receive(c.id, me, "after removal")
        assertNull(aliPhone.store.storedRecord(c.id))

        // My phone sees Ali removed too on its next read, and records it without telling anyone.
        w.service.conversationsFor(me)
        assertEquals(ConversationMembershipState.Removed, w.store.getIndex().membership(myConv.id, ali)!!.state)
        assertTrue(w.events.any { it is MessagingEvent.ParticipantRemoved && it.account == ali })

        // Rejoin: a new interval, from now — a removal-era message never arrives.
        tick(10)
        w.join(family, me, ali)
        val again = aliPhone.service.conversation(ali, c.id)!!
        assertEquals(now, again.summary.membership.joinedAt)
        assertTrue(again.messages.isEmpty())
        aliPhone.receive(c.id, me, "during removal", at = now.minusSeconds(5))
        assertTrue(aliPhone.service.conversation(ali, c.id)!!.messages.isEmpty())
        tick(1)
        aliPhone.receive(c.id, me, "welcome back")
        assertEquals(listOf("welcome back"), aliPhone.service.conversation(ali, c.id)!!.messages.map { it.body })
    }

    @Test
    fun `a dissolved circle closes its conversation and ends every membership`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.sent(c.id, "hi")
        assertTrue(w.circles.dissolve(me, family.id).isOk)
        assertNull(w.service.conversation(me, c.id))
        assertFalse(w.store.getIndex().conversation(c.id)!!.isActive)
        assertTrue(w.store.getIndex().membershipsOf(c.id).all { it.state == ConversationMembershipState.Removed })
        assertNull(w.store.storedRecord(c.id))
    }

    // ---- direct conversations ------------------------------------------------------------------

    @Test
    fun `a direct conversation needs a shared active circle, is one per pair in either direction, and closes when the relationship ends`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val work = w.circleOwnedBy(sara, listOf(me), name = "Work")
        assertEquals(MessagingError.NoSharedCircle, w.service.startDirect(me, zed).errorOrNull())
        assertEquals(MessagingError.Denied(DenialReason.CannotActOnSelf), w.service.startDirect(me, me).errorOrNull())

        val d = w.service.startDirect(me, sara).getOrNull()!!
        assertEquals(ConversationKind.Direct, d.kind)
        assertNull(d.circleId)
        // Two shared circles, one conversation; asking again finds the same one.
        assertEquals(d.id, w.service.startDirect(me, sara).getOrNull()!!.id)
        assertEquals(1, w.store.getIndex().directIndex.size)
        assertEquals(1, w.events.count { it is MessagingEvent.ConversationCreated })
        // The reverse direction on Sara's phone is the same pair key; her phone's index maps it to one conversation too.
        val saraPhone = w.phone(sara)
        val ds = saraPhone.service.startDirect(sara, me).getOrNull()!!
        assertEquals(ds.id, saraPhone.service.startDirect(sara, me).getOrNull()!!.id)
        assertEquals(DirectPairKey.of(me, sara), saraPhone.store.getIndex().directIndex.keys.single())
        assertEquals(DirectPairKey.of(me, sara), w.store.getIndex().directIndex.keys.single())
        // Both participants, nobody else.
        assertTrue(w.service.authorizeView(me, d.id).isAllowed)
        assertEquals(Decision.Denied(DenialReason.NotAConversationMember), w.service.authorizeView(ali, d.id))

        // Candidates: the people I share an active circle with, with their existing conversation.
        val candidates = w.service.directCandidates(me)
        assertEquals(listOf(sara), candidates.map { it.account })
        assertEquals(listOf(family.id, work.id).sortedBy { it.value }, candidates.single().sharedCircles)
        assertEquals(d.id, candidates.single().existing!!.id)

        // The relationship ends: no shared active circle → the direct conversation closes on both phones.
        w.sent(d.id, "hey")
        assertTrue(w.members.remove(me, family.id, sara).isOk)
        assertTrue(w.members.remove(sara, work.id, me).isOk)
        assertNull(w.service.conversation(me, d.id))
        assertEquals(Decision.Denied(DenialReason.ConversationMembershipEnded), w.service.authorizeView(me, d.id))
        assertFalse(w.store.getIndex().conversation(d.id)!!.isActive)
        assertTrue(w.store.getIndex().directIndex.isEmpty())
        assertNull(w.store.storedRecord(d.id))
        assertNull(saraPhone.service.conversation(sara, ds.id))
        assertTrue(w.service.directCandidates(me).isEmpty())
        // A new shared circle later means a new conversation, not the old one resurrected.
        w.circleOwnedBy(me, listOf(sara), name = "Again")
        val d2 = w.service.startDirect(me, sara).getOrNull()!!
        assertTrue(d2.id != d.id)
    }

    @Test
    fun `leaving a direct conversation ends it for me, purges my cache, and is refused for a circle conversation`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val d = w.service.startDirect(me, sara).getOrNull()!!
        w.sent(d.id, "bye")
        w.service.saveDraft(me, d.id, "unsent")
        assertTrue(w.service.leave(me, d.id).isOk)
        assertNull(w.service.conversation(me, d.id))
        assertNull(w.store.storedRecord(d.id))
        assertNull(w.store.getIndex().draft(d.id))
        assertTrue(w.events.any { it is MessagingEvent.ParticipantLeft && it.account == me })
        assertEquals(MessagingError.Denied(DenialReason.ConversationMembershipEnded), w.service.leave(me, d.id).errorOrNull())
        // The pair may start again: a fresh conversation, not the old one.
        assertTrue(w.service.startDirect(me, sara).getOrNull()!!.id != d.id)
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        assertEquals(MessagingError.Denied(DenialReason.ResourceMismatch), w.service.leave(me, c.id).errorOrNull())
    }

    // ---- sending ---------------------------------------------------------------------------------

    @Test
    fun `without a gateway a send is validated, authorized, persisted and rests honestly at AwaitingRemote`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        assertEquals(MessagingError.InvalidBody(MessagePolicy.Result.Blank), w.service.send(me, c.id, "   ").errorOrNull())
        assertTrue(w.service.send(me, c.id, "x".repeat(2001)).errorOrNull() is MessagingError.InvalidBody)
        assertEquals(MessagingError.NotSignedIn, w.service.send(ali, c.id, "hi").errorOrNull())
        assertEquals(MessagingError.ConversationNotFound, w.service.send(me, ConversationId("nope"), "hi").errorOrNull())

        w.service.saveDraft(me, c.id, "  hello  ")
        val result = w.service.send(me, c.id, "  hello  ").getOrNull()!!
        assertTrue(result is SendResult.AwaitingRemote)
        val m = (result as SendResult.AwaitingRemote).message
        assertEquals("hello", m.body)
        assertEquals(DeliveryState.AwaitingRemote, m.delivery)
        assertEquals(0L, m.localSequence)
        assertNull(m.serverSequence)
        assertEquals(m, w.store.storedRecord(c.id)!!.messages.single())
        assertNull("the draft is cleared by the send", w.store.getIndex().draft(c.id))
        assertTrue(w.events.any { it is MessagingEvent.MessageSent && it.messageId == m.id })
        // Nothing to retry: it is waiting, not failed.
        assertEquals(MessagingError.NothingToRetry, w.service.retry(me, c.id, m.id).errorOrNull())
        // The list shows it pending and read (mine); a received message is unread.
        val summary = w.service.conversationsFor(me).summaries.single()
        assertTrue(summary.hasPendingSend)
        assertEquals(0, summary.unread)
        w.receive(c.id, sara, "hi back")
        assertEquals(1, w.service.conversationsFor(me).summaries.single().unread)
    }

    @Test
    fun `with a gateway the acknowledgement alone moves delivery, a retry reuses the operation id, and attempts are bounded`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Accept
            val sent = w.service.send(me, c.id, "one").getOrNull()!! as SendResult.Sent
            assertTrue(sent.message.delivery is DeliveryState.Sent)
            assertEquals(100L, sent.message.serverSequence)
            assertEquals(gateway.serverClock, sent.message.serverCreatedAt)

            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val failed = w.service.send(me, c.id, "two").getOrNull()!! as SendResult.Failed
            assertEquals(FailureReason.Unavailable, failed.reason)
            val opId = failed.message.operationId
            // Retry while unavailable, then the backend comes back: the same operation id every time.
            assertTrue(w.service.retry(me, c.id, failed.message.id).getOrNull() is SendResult.Failed)
            gateway.script = FakeMessagingSyncGateway.Script.Accept
            val retried = w.service.retry(me, c.id, failed.message.id).getOrNull()!! as SendResult.Sent
            assertEquals(2, retried.message.retryCount)
            assertEquals(3, gateway.sent.count { it.operationId == opId })
            assertTrue(gateway.sent.filter { it.operationId == opId }.all { (it as SendOperation.SendMessage).messageId == failed.message.id })
            assertEquals(2, w.store.storedRecord(c.id)!!.messages.size)
            assertEquals(MessagingError.NothingToRetry, w.service.retry(me, c.id, failed.message.id).errorOrNull())

            // Bounded: three attempts, then exhausted.
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val third = w.service.send(me, c.id, "three").getOrNull()!! as SendResult.Failed
            repeat(3) { w.service.retry(me, c.id, third.message.id) }
            assertEquals(MessagingError.RetriesExhausted, w.service.retry(me, c.id, third.message.id).errorOrNull())
            // A rejection is never retryable; only the sender may retry anything.
            gateway.script = FakeMessagingSyncGateway.Script.Reject(FailureReason.Rejected)
            val rejected = w.service.send(me, c.id, "four").getOrNull()!! as SendResult.Failed
            assertEquals(MessagingError.NothingToRetry, w.service.retry(me, c.id, rejected.message.id).errorOrNull())
            gateway.script = FakeMessagingSyncGateway.Script.Unauthorized
            val unauthorized = w.service.send(me, c.id, "five").getOrNull()!! as SendResult.Failed
            assertEquals(FailureReason.Unauthorized, unauthorized.reason)
            assertTrue(w.service.conversationsFor(me).summaries.single().hasFailedSend)
        }
    }

    @Test
    fun `a send that failed only because the server was unreachable goes out on its own once a pull succeeds`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val unreached = (w.service.send(me, c.id, "while the server was down").getOrNull() as SendResult.Failed).message
            gateway.script = FakeMessagingSyncGateway.Script.Reject(FailureReason.Rejected)
            val refused = (w.service.send(me, c.id, "refused").getOrNull() as SendResult.Failed).message

            // The server answers again: the next pull offers the unreached send, once, with its own id.
            gateway.script = FakeMessagingSyncGateway.Script.Accept
            w.service.pull()
            val after = w.store.storedRecord(c.id)!!.messages
            assertTrue(after.first { it.id == unreached.id }.delivery is DeliveryState.Sent)
            // A refusal is not retried automatically: the server already said no.
            assertTrue(after.first { it.id == refused.id }.delivery is DeliveryState.Failed)
            w.service.pull()
            assertEquals("sent once failing, once on recovery — never again", 2, gateway.sent.count { it.operationId == unreached.operationId })
        }
    }

    @Test
    fun `a storage failure on send leaves nothing behind and reports it`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.store.failNextWrites = 1
        assertEquals(MessagingError.StorageUnavailable, w.service.send(me, c.id, "lost?").errorOrNull())
        assertNull(w.store.storedRecord(c.id)?.messages?.firstOrNull())
        assertTrue(w.events.none { it is MessagingEvent.MessageSent })
    }

    // ---- edit, delete, react -------------------------------------------------------------------

    @Test
    fun `editing and deleting for everyone are the sender's alone, tombstone locally and queue for the backend`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val m = w.sent(c.id, "typo")
        val theirs = w.receive(c.id, sara, "theirs")
        assertEquals(MessagingError.Denied(DenialReason.NotTheSender), w.service.edit(me, c.id, theirs, "hack").errorOrNull())
        assertEquals(MessagingError.Denied(DenialReason.NotTheSender), w.service.deleteForEveryone(me, c.id, theirs).errorOrNull())
        tick()
        val edited = w.service.edit(me, c.id, m.id, "fixed").getOrNull()!!
        assertEquals("fixed", edited.body)
        assertEquals(1, edited.revision)
        assertEquals(now, edited.editedAt)
        val edit = w.store.storedRecord(c.id)!!.outbox.single() as PendingOperation.Edit
        assertEquals(DeliveryState.AwaitingRemote, edit.delivery)
        assertEquals(1, edit.revision)

        tick()
        val deleted = w.service.deleteForEveryone(me, c.id, m.id).getOrNull()!!
        assertTrue(deleted.isDeleted)
        assertEquals("", deleted.body)
        // The pending edit is dropped; the delete waits for the backend.
        val outbox = w.store.storedRecord(c.id)!!.outbox
        assertEquals(1, outbox.size)
        assertTrue(outbox.single() is PendingOperation.DeleteForEveryone)
        assertTrue(w.service.conversation(me, c.id)!!.messages.first { it.id == m.id }.isDeleted)
        assertEquals(MessagingError.MessageNotFound, w.service.edit(me, c.id, m.id, "again").errorOrNull())
        assertEquals(deleted, w.service.deleteForEveryone(me, c.id, m.id).getOrNull())
    }

    @Test
    fun `delete for me hides a message on this phone only and survives reload`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val theirs = w.receive(c.id, sara, "for both")
        assertTrue(w.service.deleteForMe(me, c.id, theirs).isOk)
        assertTrue(w.service.conversation(me, c.id)!!.messages.isEmpty())
        assertNull(w.service.conversationsFor(me).summaries.single().lastMessage)
        // The message fact is untouched: the store still holds it, not deleted, and nothing leaves this phone.
        assertEquals(1, w.store.storedRecord(c.id)!!.messages.size)
        assertFalse(w.store.storedRecord(c.id)!!.messages.single().isDeleted)
        assertTrue(w.store.storedRecord(c.id)!!.outbox.isEmpty())
        assertTrue(w.events.none { it is MessagingEvent.MessageSent })
        // The hidden set is persisted with my record and survives a reload.
        w.store.unbind(); w.store.bind(me)
        assertTrue(w.service.conversation(me, c.id)!!.messages.isEmpty())
        assertEquals(MessagingError.MessageNotFound, w.service.deleteForMe(me, c.id, MessageId("nope")).errorOrNull())
    }

    @Test
    fun `reactions are one per person, withdrawable, only on visible messages, and queued for the backend`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara, ali))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val theirs = w.receive(c.id, sara, "news")
        val reacted = w.service.react(me, c.id, theirs, "👍").getOrNull()!!
        assertEquals(listOf(Reaction(me, "👍", now)), reacted.reactions)
        tick()
        val changed = w.service.react(me, c.id, theirs, "❤️").getOrNull()!!
        assertEquals(listOf(Reaction(me, "❤️", now)), changed.reactions)
        val withdrawn = w.service.react(me, c.id, theirs, null).getOrNull()!!
        assertTrue(withdrawn.reactions.isEmpty())
        // One React operation per message in the outbox: the latest.
        val ops = w.store.storedRecord(c.id)!!.outbox.filterIsInstance<PendingOperation.React>()
        assertEquals(1, ops.size)
        assertNull(ops.single().emoji)
        // A hidden or unknown message cannot be reacted to.
        assertEquals(MessagingError.MessageNotFound, w.service.react(me, c.id, MessageId("nope"), "👍").errorOrNull())
        w.service.deleteForMe(me, c.id, theirs)
        assertEquals(MessagingError.MessageNotFound, w.service.react(me, c.id, theirs, "👍").errorOrNull())
        // A late joiner's phone never has the message: the interval refuses it at the door.
        tick(60)
        w.join(family, me, zed)
        val zedPhone = w.phone(zed)
        val zc = zedPhone.service.openCircleConversation(zed, family.id).getOrNull()!!
        val old = zedPhone.receive(zc.id, sara, "news", at = start)
        assertEquals(MessagingError.MessageNotFound, zedPhone.service.react(zed, zc.id, old, "👍").errorOrNull())
    }

    // ---- read state, drafts, organisation, labels -----------------------------------------------

    @Test
    fun `read state is monotonic, unread counts only others' visible messages, and receipts are queued only when opted in`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.receive(c.id, sara, "1"); tick(); w.receive(c.id, sara, "2"); tick(); w.sent(c.id, "3")
        assertEquals(2, w.service.conversationsFor(me).summaries.single().unread)
        assertEquals(0L, w.service.conversation(me, c.id)!!.firstUnreadSequence)
        assertTrue(w.service.markRead(me, c.id, 1).isOk)
        assertEquals(0, w.service.conversationsFor(me).summaries.single().unread)
        assertNull(w.service.conversation(me, c.id)!!.firstUnreadSequence)
        // Backwards is a no-op.
        assertTrue(w.service.markRead(me, c.id, 0).isOk)
        assertEquals(1L, w.store.getIndex().readState(c.id)!!.lastReadSequence)
        // No receipt was queued: the default is quiet.
        assertTrue(w.store.storedRecord(c.id)!!.outbox.none { it is PendingOperation.ReadReceipt })
        // Opt in: the next read queues one receipt for the newest message by someone else.
        w.service.setPreferences(me) { it.copy(shareReadReceipts = true) }
        tick(); val four = w.receive(c.id, sara, "4")
        w.service.markRead(me, c.id, 3)
        val receipt = w.store.storedRecord(c.id)!!.outbox.filterIsInstance<PendingOperation.ReadReceipt>().single()
        assertEquals(four, receipt.messageId)
        // Muted conversations do not count toward the unread total, but keep their own count.
        tick(); w.receive(c.id, sara, "5")
        assertEquals(1, w.service.conversationsFor(me).unreadTotal)
        w.service.setOrganization(me, c.id) { it.copy(muted = true) }
        assertEquals(0, w.service.conversationsFor(me).unreadTotal)
        assertEquals(1, w.service.conversationsFor(me).summaries.single().unread)
        assertEquals(setOf(c.id), w.service.mutedConversations(me))
    }

    @Test
    fun `drafts are local, bounded, never messages, and cleared when blank`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        assertTrue(w.service.saveDraft(me, c.id, "thinking…").isOk)
        assertEquals("thinking…", w.service.conversationsFor(me).summaries.single().draft!!.text)
        assertTrue(w.store.storedRecord(c.id)?.messages.isNullOrEmpty())
        assertTrue(w.events.none { it is MessagingEvent.MessageSent })
        assertTrue(w.service.saveDraft(me, c.id, "  ").isOk)
        assertNull(w.store.getIndex().draft(c.id))
        assertTrue(w.service.saveDraft(me, c.id, "x".repeat(MessagePolicy.HARD_MAX_LENGTH + 1)).errorOrNull() is MessagingError.InvalidBody)
        assertEquals(MessagingError.ConversationNotFound, w.service.saveDraft(me, ConversationId("nope"), "x").errorOrNull())
    }

    @Test
    fun `pinned conversations come first in pin order, then by latest message, archived last`() = world { w ->
        val a = w.service.openCircleConversation(me, w.circleOwnedBy(me, listOf(sara), "A").id).getOrNull()!!
        val b = w.service.openCircleConversation(me, w.circleOwnedBy(me, listOf(sara), "B").id).getOrNull()!!
        val d = w.service.startDirect(me, sara).getOrNull()!!
        tick(); w.sent(a.id, "a")
        tick(); w.sent(b.id, "b")
        tick(); w.sent(d.id, "d")
        assertEquals(listOf(d.id, b.id, a.id), w.service.conversationsFor(me).summaries.map { it.id })
        w.service.setOrganization(me, a.id) { it.copy(pinned = true) }
        w.service.setOrganization(me, b.id) { it.copy(pinned = true) }
        assertEquals(listOf(a.id, b.id, d.id), w.service.conversationsFor(me).summaries.map { it.id })
        assertTrue(w.store.getIndex().organization(a.id).pinOrder < w.store.getIndex().organization(b.id).pinOrder)
        w.service.setOrganization(me, a.id) { it.copy(pinned = false) }
        w.service.setOrganization(me, d.id) { it.copy(archived = true) }
        assertEquals(listOf(b.id, a.id, d.id), w.service.conversationsFor(me).summaries.map { it.id })
        assertEquals(0, w.store.getIndex().organization(a.id).pinOrder)
        // Archiving changes nothing but the order: still a member, still sendable.
        assertTrue(w.service.send(me, d.id, "still here").isOk)
        assertEquals(MessagingError.ConversationNotFound, w.service.setOrganization(me, ConversationId("nope")) { it }.errorOrNull())
    }

    @Test
    fun `labels are local names the owner chooses - bounded, clearable, never sent`() = world { w ->
        w.circleOwnedBy(me, listOf(sara))
        assertTrue(w.service.setLabel(me, sara, "  Sara  ").isOk)
        assertEquals("Sara", w.service.conversationsFor(me).labels[sara]!!.label)
        assertEquals("Sara", w.service.directCandidates(me).single().label!!.label)
        assertTrue(w.service.setLabel(me, sara, "x".repeat(PersonLabel.MAX_LENGTH + 1)).errorOrNull() is MessagingError.InvalidBody)
        assertTrue(w.service.setLabel(me, sara, "").isOk)
        assertNull(w.service.conversationsFor(me).labels[sara])
        assertTrue(w.events.none { it is MessagingEvent.MessageSent })
    }

    // ---- ingestion -----------------------------------------------------------------------------

    private fun remote(c: ConversationId, seq: Long, at: Instant, sender: AccountId, body: String, id: String = "remote-$seq") =
        RemoteChange.NewMessage(c, seq, at, MessageId(id), OperationId("op-$id"), sender, body)

    @Test
    fun `remote ingestion is authorized, deduplicated, held to the interval, and the only producer of MessageReceived`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val other = ConversationId("not-mine")
        val batch = RemoteBatch(
            listOf(
                remote(c.id, 2, now.plusSeconds(2), sara, "second"),
                remote(c.id, 1, now.plusSeconds(1), sara, "first"),
                remote(c.id, 1, now.plusSeconds(1), sara, "first again"),          // same message id: once
                remote(c.id, 0, now.minusSeconds(100), sara, "before I joined"),   // outside my interval
                remote(other, 5, now, sara, "wrong conversation")
            ),
            MessagingSyncCursor("c-9")
        )
        assertEquals(2, w.service.ingest(batch))
        val messages = w.service.conversation(me, c.id)!!.messages
        assertEquals(listOf("first", "second"), messages.map { it.body })
        assertTrue(messages.all { it.delivery is DeliveryState.Delivered && it.serverSequence != null })
        assertEquals(MessagingSyncCursor("c-9"), w.store.getIndex().cursor)
        assertEquals(2, w.events.count { it is MessagingEvent.MessageReceived })
        assertEquals(2, w.service.conversationsFor(me).summaries.single().unread)
        // Ingesting the same batch again changes nothing.
        assertEquals(0, w.service.ingest(batch))
        assertEquals(2, w.events.count { it is MessagingEvent.MessageReceived })
    }

    @Test
    fun `a conversation the server lists but this phone never held is adopted, with the server's intervals and history`() = world { w ->
        // A fresh sign-in, a reinstall, a second app: the server has the conversation, the phone has nothing.
        val family = w.circleOwnedBy(me, listOf(sara))
        val server = ConversationId("server-issued-1")
        val joined = now.minusSeconds(3600)
        val listed = RemoteConversation(
            server, ConversationKind.Circle, family.id, sara, joined, null,
            listOf(ConversationMembership(server, me, ConversationMembershipState.Active, joined), ConversationMembership(server, sara, ConversationMembershipState.Active, joined))
        )
        val batch = RemoteBatch(
            listOf(
                remote(server, 1, now.minusSeconds(1800), sara, "sent while this phone was away"),
                remote(server, 0, joined.minusSeconds(60), sara, "before I joined")
            ),
            MessagingSyncCursor("c-1"),
            listOf(listed, RemoteConversation(ConversationId("not-mine"), ConversationKind.Circle, family.id, sara, joined, null, emptyList()))
        )
        assertEquals(1, w.service.ingest(batch))
        val summary = w.service.conversationsFor(me).summaries.single()
        assertEquals(server, summary.id)
        assertEquals(listOf("sent while this phone was away"), w.service.conversation(me, server)!!.messages.map { it.body })
        // Adopting is not starting: nobody is told a conversation began.
        assertTrue(w.events.none { it is MessagingEvent.ConversationCreated })
        // And sending in it goes to the server's id, not a new local one.
        assertEquals(server, w.service.openCircleConversation(me, family.id).getOrNull()!!.id)
    }

    @Test
    fun `a listed conversation whose circle has not synced yet waits for the next pull instead of being guessed`() = world { w ->
        val unknownCircle = com.cirava.app.domain.circle.CircleId("circle-not-synced")
        val server = ConversationId("server-issued-2")
        val listed = RemoteConversation(server, ConversationKind.Circle, unknownCircle, sara, now, null,
            listOf(ConversationMembership(server, me, ConversationMembershipState.Active, now)))
        assertEquals(0, w.service.ingest(RemoteBatch(listOf(remote(server, 1, now, sara, "hello")), MessagingSyncCursor("past-it"), listOf(listed))))
        assertTrue(w.service.conversationsFor(me).summaries.isEmpty())
        // The position is not moved past a conversation that was skipped: the next pull reads it again.
        assertEquals(null, w.store.getIndex().cursor)
    }

    @Test
    fun `my own messages from another device arrive as sent history, without a received event`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val server = ConversationId("server-issued-3")
        val joined = now.minusSeconds(3600)
        val listed = RemoteConversation(server, ConversationKind.Circle, family.id, me, joined, null,
            listOf(ConversationMembership(server, me, ConversationMembershipState.Active, joined)))
        w.service.ingest(RemoteBatch(listOf(remote(server, 1, now.minusSeconds(60), me, "written on my other phone")), MessagingSyncCursor("c-2"), listOf(listed)))
        val mine = w.service.conversation(me, server)!!.messages.single()
        assertEquals("written on my other phone", mine.body)
        assertTrue(mine.delivery is DeliveryState.Sent)
        assertTrue(w.events.none { it is MessagingEvent.MessageReceived })
        assertEquals(MessagingSyncCursor("c-2"), w.store.getIndex().cursor)
    }

    @Test
    fun `a remote batch settles my own sends, applies edits, deletions, reactions and read receipts from others`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        val mine = w.sent(c.id, "mine")
        val theirs = w.receive(c.id, sara, "theirs")
        val batch = RemoteBatch(
            listOf(
                RemoteChange.NewMessage(c.id, 2, now.plusSeconds(2), mine.id, mine.operationId, me, mine.body),
                RemoteChange.DeliveredToOthers(c.id, 3, now.plusSeconds(3), mine.id),
                RemoteChange.Edited(c.id, 4, now.plusSeconds(4), theirs, 1, "theirs, edited"),
                RemoteChange.Reacted(c.id, 5, now.plusSeconds(5), mine.id, sara, "❤️"),
                RemoteChange.Read(c.id, 6, now.plusSeconds(6), sara, mine.id),
                RemoteChange.Deleted(c.id, 7, now.plusSeconds(7), theirs)
            ),
            null
        )
        w.service.ingest(batch)
        val view = w.service.conversation(me, c.id)!!
        val settled = view.messages.first { it.id == mine.id }
        assertTrue(settled.delivery is DeliveryState.Delivered)
        assertEquals(2L, settled.serverSequence)
        assertEquals(listOf(Reaction(sara, "❤️", now.plusSeconds(5))), settled.reactions)
        val edited = view.messages.first { it.id == theirs }
        assertTrue(edited.isDeleted)
        assertEquals(1, edited.revision)
        assertEquals(RemoteReadReceipt(sara, settled.localSequence, now.plusSeconds(6)), view.receipts.single())
        // My own send never produces a MessageReceived for me.
        assertEquals(1, w.events.count { it is MessagingEvent.MessageReceived })
    }

    @Test
    fun `pull asks the gateway from the stored cursor and ingests what comes back`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.pending = listOf(
                RemoteBatch(listOf(remote(c.id, 1, now, sara, "one")), MessagingSyncCursor("after-1")),
                RemoteBatch(listOf(remote(c.id, 2, now, sara, "two")), MessagingSyncCursor("after-2"))
            )
            assertEquals(1, w.service.pull())
            assertEquals(MessagingSyncCursor("after-1"), w.store.getIndex().cursor)
            assertEquals(1, w.service.pull())
            assertEquals(MessagingSyncCursor("after-2"), w.store.getIndex().cursor)
            assertEquals(0, w.service.pull())
            assertEquals(listOf("one", "two"), w.service.conversation(me, c.id)!!.messages.map { it.body })
        }
    }

    @Test
    fun `without a gateway a pull does nothing at all`() = world { w ->
        assertEquals(0, w.service.pull())
    }

    // ---- session and ownership -----------------------------------------------------------------

    @Test
    fun `sign-out wipes everything, expiry only blocks, and another account never sees the first one's data`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.sent(c.id, "private")
        w.service.saveDraft(me, c.id, "draft")
        w.service.setLabel(me, sara, "S")
        w.service.setOrganization(me, c.id) { it.copy(pinned = true) }

        // Expired: blocked, encrypted record kept for the same owner's return.
        w.identity.state.value = SessionState.Expired(session(me)); advanceUntilIdle()
        assertEquals(MessagingStoreStatus.NoOwner, w.store.status.value)
        assertTrue(w.service.conversationsFor(me).summaries.isEmpty())
        assertEquals(MessagingError.NotSignedIn, w.service.send(me, c.id, "x").errorOrNull())
        assertEquals(Decision.Denied(DenialReason.NotAConversationMember), w.service.authorizeView(me, c.id))
        assertNotNull(w.store.storedIndexOrNull())
        w.identity.state.value = SessionState.Authenticated(session(me)); advanceUntilIdle()
        assertEquals("private", w.service.conversation(me, c.id)!!.messages.single().body)
        assertEquals("draft", w.store.getIndex().draft(c.id)!!.text)

        // A different owner on the same phone: the store is reset before anything is shown.
        w.identity.state.value = SessionState.Authenticated(session(ali)); advanceUntilIdle()
        assertEquals(ali, w.store.owner.value)
        assertTrue(w.service.conversationsFor(ali).summaries.isEmpty())
        assertNull(w.service.conversation(ali, c.id))
        assertTrue(w.store.getIndex().drafts.isEmpty() && w.store.getIndex().labels.isEmpty() && w.store.getIndex().organization.isEmpty())
        assertNull(w.store.storedRecord(c.id))
        assertEquals(1, w.store.wipes)

        // Sign-out: wiped outright.
        w.identity.state.value = SessionState.Authenticated(session(me)); advanceUntilIdle()
        val again = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.sent(again.id, "second life")
        w.identity.state.value = SessionState.Unauthenticated; advanceUntilIdle()
        assertEquals(MessagingStoreStatus.NoOwner, w.store.status.value)
        assertNull(w.store.storedIndexOrNull())
        assertNull(w.store.storedRecord(again.id))
        // Revoked wipes too.
        w.identity.state.value = SessionState.Authenticated(session(me)); advanceUntilIdle()
        w.sent(w.service.openCircleConversation(me, family.id).getOrNull()!!.id, "third")
        w.identity.state.value = SessionState.Revoked; advanceUntilIdle()
        assertNull(w.store.storedIndexOrNull())
        assertEquals(3, w.store.wipes)
    }

    @Test
    fun `a stale or foreign conversation id discloses nothing`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.sent(c.id, "x")
        assertNull(w.service.conversation(ali, c.id))
        assertNull(w.service.conversation(me, ConversationId("made-up")))
        assertEquals(Decision.Denied(DenialReason.NotAConversationMember), w.service.authorizeView(me, ConversationId("made-up")))
        assertEquals(Decision.Denied(DenialReason.NotAConversationMember), w.service.authorizeView(ali, c.id))
        assertEquals(MessagingError.ConversationNotFound, w.service.markRead(me, ConversationId("made-up"), 5).errorOrNull())
        assertEquals(MessagingError.NotSignedIn, w.service.markRead(ali, c.id, 5).errorOrNull())
        // Another phone that somehow learns my conversation id gets nothing: it has no such conversation.
        assertNull(w.phone(ali).service.conversation(ali, c.id))
        assertEquals(0, w.phone(ali).service.ingest(RemoteBatch(listOf(remote(c.id, 1, now, me, "leak?")), null)))
    }

    @Test
    fun `an unusable store answers nothing and refuses every write`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        w.store.bindFailsWith = MessagingStoreStatus.Corrupt
        w.store.unbind(); w.store.bind(me)
        assertEquals(MessagingStoreStatus.Corrupt, w.store.status.value)
        assertTrue(w.service.conversationsFor(me).summaries.isEmpty())
        assertEquals(MessagingError.StorageUnavailable, w.service.send(me, c.id, "x").errorOrNull())
        assertNull(w.service.conversation(me, c.id))
    }

    @Test
    fun `nothing is served before a session exists`() = world(initial = SessionState.Unauthenticated) { w ->
        assertEquals(MessagingError.NotSignedIn, w.service.startDirect(me, sara).errorOrNull())
        assertTrue(w.service.conversationsFor(me).summaries.isEmpty())
        assertTrue(w.service.directCandidates(me).isEmpty())
    }

    @Test
    fun `retention keeps the newest window per conversation`() = world { w ->
        val family = w.circleOwnedBy(me, listOf(sara))
        val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
        repeat(MessagingRetentionPolicy.InitialDefaults.maxMessagesPerConversation + 5) { i -> tick(); w.sent(c.id, "m$i") }
        val kept = w.store.storedRecord(c.id)!!.messages
        assertEquals(MessagingRetentionPolicy.InitialDefaults.maxMessagesPerConversation, kept.size)
        assertEquals("m5", kept.first().body)
        assertEquals(Duration.ofSeconds(1), Duration.between(kept[0].createdAt, kept[1].createdAt))
    }

    // ---- the drain (docs/adr/0045) ---------------------------------------------------------------

    @Test
    fun `a message typed with no network leaves by itself when the network comes back`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val failed = w.service.send(me, c.id, "on my way").getOrNull()!! as SendResult.Failed
            assertEquals(FailureReason.Unavailable, failed.reason)

            // Before Phase 16 this was the end of it: the only way out was for the person to notice
            // the failed message and tap retry, so "waiting to sync" was true and stayed true.
            gateway.script = FakeMessagingSyncGateway.Script.Accept
            assertEquals(1, w.service.drain())

            val stored = w.store.storedRecord(c.id)!!.messages.single()
            assertTrue("the queue sent it without anybody asking", stored.delivery is DeliveryState.Sent)
            assertEquals("and exactly once", 1, w.store.storedRecord(c.id)!!.messages.size)
        }
    }

    @Test
    fun `two messages queued offline arrive in the order they were typed, and stay two messages`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            w.service.send(me, c.id, "Hello")
            tick()
            w.service.send(me, c.id, "Are you home?")

            // Only what the drain itself offered; the two failed attempts are already in the list.
            val beforeDrain = gateway.sent.size
            gateway.script = FakeMessagingSyncGateway.Script.Accept
            assertEquals(2, w.service.drain())

            // This is why messaging keeps its own queue rather than the planner's: the planner's
            // collapses by key, which is right for "mark read" and would turn these two into one.
            val bodies = gateway.sent.drop(beforeDrain).filterIsInstance<SendOperation.SendMessage>().map { it.body }
            assertEquals("oldest first, both of them", listOf("Hello", "Are you home?"), bodies)
            assertEquals(2, w.store.storedRecord(c.id)!!.messages.count { it.delivery is DeliveryState.Sent })
        }
    }

    @Test
    fun `draining twice cannot produce a second message`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val failed = w.service.send(me, c.id, "once").getOrNull()!! as SendResult.Failed
            val operation = failed.message.operationId

            gateway.script = FakeMessagingSyncGateway.Script.Accept
            w.service.drain()
            w.service.drain()

            // The operation id is what makes this safe, and it is the same id every time it is
            // offered — so the second drain is answered Duplicate rather than creating anything.
            assertEquals(1, w.store.storedRecord(c.id)!!.messages.size)
            assertTrue(gateway.sent.count { it.operationId == operation } >= 1)
            assertTrue(w.store.storedRecord(c.id)!!.messages.single().delivery is DeliveryState.Sent)
        }
    }

    @Test
    fun `a dead network stops the drain rather than being hammered message by message`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            repeat(3) { i -> w.service.send(me, c.id, "line $i"); tick() }
            val before = gateway.sent.size

            assertEquals("nothing got through", 0, w.service.drain())
            assertEquals("and it stopped after the first wall, not after three", before + 1, gateway.sent.size)
        }
    }

    @Test
    fun `a message the server refuses is stepped over, and the queue behind it still goes`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            w.service.send(me, c.id, "refused")
            tick()
            w.service.send(me, c.id, "fine")

            // A refusal is about one message; the connection is working, so the rest must not be
            // held hostage by it.
            gateway.script = FakeMessagingSyncGateway.Script.Reject(FailureReason.Rejected)
            w.service.drain()
            val offered = gateway.sent.filterIsInstance<SendOperation.SendMessage>().map { it.body }
            assertTrue("both were offered: $offered", offered.containsAll(listOf("refused", "fine")))
        }
    }

    @Test
    fun `follow-ups queued offline are replayed too`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            val mine = (w.service.send(me, c.id, "seven").getOrNull()!! as SendResult.Sent).message

            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            w.service.edit(me, c.id, mine.id, "eight")
            w.service.react(me, c.id, mine.id, "👍")
            assertEquals("both are waiting", 2, w.store.storedRecord(c.id)!!.outbox.size)

            gateway.script = FakeMessagingSyncGateway.Script.Accept
            w.service.drain()

            assertTrue("the outbox emptied", w.store.storedRecord(c.id)!!.outbox.isEmpty())
            assertTrue(gateway.sent.filterIsInstance<SendOperation.FollowUp>().any { it.operation is PendingOperation.Edit })
            assertTrue(gateway.sent.filterIsInstance<SendOperation.FollowUp>().any { it.operation is PendingOperation.React })
        }
    }

    @Test
    fun `with no gateway there is nothing to drain and nothing is claimed`() {
        world(gateway = null) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val c = w.service.openCircleConversation(me, family.id).getOrNull()!!
            w.service.send(me, c.id, "waiting")

            assertEquals(0, w.service.drain())
            val stored = w.store.storedRecord(c.id)!!.messages.single()
            assertEquals("still honestly waiting", DeliveryState.AwaitingRemote, stored.delivery)
        }
    }
    /**
     * An identity repository that behaves like the real one at a cold start: `sessionState` begins at
     * the `Unauthenticated` **placeholder**, and the stored session only becomes visible when
     * `awaitSessionState` reads the store. The shared [Identity] double cannot model this, because its
     * `awaitSessionState` just returns whatever the flow already holds — so with it, "Unauthenticated
     * at start" is indistinguishable from a genuine sign-out, and a test using it passes either way.
     */
    private class RestoringIdentity(private val restored: SessionState) : IdentityRepository {
        val state = MutableStateFlow<SessionState>(SessionState.Unauthenticated)
        var reads = 0
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState(): SessionState { reads++; state.value = restored; return restored }
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    @Test
    fun `a cold start does not wipe the store before the stored session has been read`() = runTest {
        // The Phase 17 offline gate's finding, as a unit test.
        //
        // On the phone: a message queued with the network down survived being force-stopped, and then
        // vanished the moment the app was launched again. The encrypted record was on disk the whole
        // time — the app deleted it, because the collector saw the `Unauthenticated` placeholder
        // before the stored session had been read and treated it as a sign-out.
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        try {
            val identity = RestoringIdentity(SessionState.Authenticated(session(me)))
            val store = MemoryMessagingRepository()
            val service = MessagingService(
                store, LocalCircleRepository(), identity, Optional.empty(), Optional.empty(),
                MessagePolicy.InitialDefaults, RetryPolicy.InitialDefaults, clock, scope
            )
            service.start()
            advanceUntilIdle()

            // Nothing was destroyed on the way to finding out there was a session.
            assertEquals("the store was wiped while the session was still unknown", 0, store.wipes)
            assertEquals(me, store.owner.value)
            // And the store was consulted, so this is not passing because `start` did nothing at all.
            assertEquals(1, identity.reads)
        } finally {
            scope.cancel()
        }
    }

    // ---- the server names a conversation (gap B) -------------------------------------------------

    @Test
    fun `opening a circle conversation asks the server for its id, and uses the one it gives`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val conversation = w.service.openCircleConversation(me, family.id).getOrNull()!!

            // The defect this repairs: `MessagingService` minted a local UUID, the server had never
            // issued it, and every message addressed to it was correctly refused with
            // ConversationUnavailable. Circle messaging from a phone had never worked end to end.
            assertEquals(listOf("circle:${family.id.value}"), gateway.opened)
            assertTrue(
                "the conversation carries the server's id, not one this phone invented: ${conversation.id.value}",
                conversation.id.value.startsWith("srv-conv-")
            )

            // And a second open reuses it without asking again -- an id already held is authoritative.
            val again = w.service.openCircleConversation(me, family.id).getOrNull()!!
            assertEquals(conversation.id, again.id)
            assertEquals("asked exactly once", 1, gateway.opened.size)
        }
    }

    @Test
    fun `a direct conversation is named by the server too`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            w.circleOwnedBy(me, listOf(sara))
            val conversation = w.service.startDirect(me, sara).getOrNull()!!
            assertEquals(listOf("direct:${sara.value}"), gateway.opened)
            assertTrue(conversation.id.value, conversation.id.value.startsWith("srv-conv-"))
        }
    }

    @Test
    fun `with no route, a new conversation is not opened and no local id is invented`() {
        val gateway = FakeMessagingSyncGateway().apply { script = FakeMessagingSyncGateway.Script.Unavailable }
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val outcome = w.service.openCircleConversation(me, family.id)

            // The whole point. Inventing an id here is what produced a conversation no server would
            // ever recognise; refusing is the honest answer, and the same tap succeeds once there is
            // a route. Nothing is written, so there is no half-made conversation to reconcile later.
            assertEquals(MessagingError.ConversationUnavailableOffline, outcome.errorOrNull())
            assertEquals(0, w.store.getIndex().conversations.size)
            assertTrue("no ConversationCreated event for a conversation that was not created", w.events.none { it is MessagingEvent.ConversationCreated })
        }
    }

    @Test
    fun `a conversation already open still accepts messages with no route`() {
        val gateway = FakeMessagingSyncGateway()
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            val conversation = w.service.openCircleConversation(me, family.id).getOrNull()!!

            // Offline only blocks *naming* a new conversation. The offline gate's steps 1-5 prove a
            // queued send survives a dead process, and that must keep working -- a fix that made
            // messaging need the network would be a regression dressed as a repair.
            gateway.script = FakeMessagingSyncGateway.Script.Unavailable
            val sent = w.service.send(me, conversation.id, "still queues").getOrNull()
            assertNotNull("the message was accepted into the queue", sent)
            assertEquals("asked only for the original open", 1, gateway.opened.size)
        }
    }

    @Test
    fun `a server refusal is reported as its own reason, not as a storage failure`() {
        val gateway = FakeMessagingSyncGateway().apply { script = FakeMessagingSyncGateway.Script.Unauthorized }
        world(gateway) { w ->
            val family = w.circleOwnedBy(me, listOf(sara))
            // A refusal is final and an offline is temporary; a caller that conflated them would
            // retry forever on one and give up on the other.
            assertEquals(MessagingError.NotSignedIn, w.service.openCircleConversation(me, family.id).errorOrNull())
        }
    }
}
