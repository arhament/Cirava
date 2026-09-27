package com.cirava.app.domain.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The pure messaging models and policies: what they accept, what they refuse, what they compute. */
class MessagingModelTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val conv = ConversationId("conv-1")

    // ---- message policy ------------------------------------------------------------------------

    @Test
    fun `blank and whitespace-only text is Blank, ordinary text is trimmed and kept exactly`() {
        val p = MessagePolicy()
        assertEquals(MessagePolicy.Result.Blank, p.validate(""))
        assertEquals(MessagePolicy.Result.Blank, p.validate("   \n\t "))
        assertEquals(MessagePolicy.Result.Valid("hello there"), p.validate("  hello there  "))
        assertEquals(MessagePolicy.Result.Valid("سلام — 你好 — 😀👍🏽"), p.validate("سلام — 你好 — 😀👍🏽"))
    }

    @Test
    fun `line breaks are kept and folded to LF, other control and format characters are dropped`() {
        val p = MessagePolicy()
        assertEquals(MessagePolicy.Result.Valid("a\nb\nc"), p.validate("a\r\nb\rc"))
        assertEquals(MessagePolicy.Result.Valid("tab\tkept"), p.validate("tab\tkept"))
        // NUL, bell, and a right-to-left override (how text is made to lie) are removed silently.
        assertEquals(MessagePolicy.Result.Valid("clean"), p.validate("cl\u0000e\u0007an\u202E"))
        // A zero-width joiner inside an emoji sequence, a variation selector and a skin tone are the text itself: kept.
        assertEquals(MessagePolicy.Result.Valid("👨\u200D👩\u200D👧 ❤\uFE0F 👍🏽"), p.validate("👨\u200D👩\u200D👧 ❤\uFE0F 👍🏽"))
        // Isolates and a C1 control go too.
        assertEquals(MessagePolicy.Result.Valid("ab"), p.validate("\u2066a\u2069b\u0085"))
    }

    @Test
    fun `the limit counts code points, exactly at the boundary`() {
        val p = MessagePolicy(maxLength = 10)
        assertEquals(MessagePolicy.Result.Valid("1234567890"), p.validate("1234567890"))
        assertEquals(MessagePolicy.Result.TooLong(11, 10), p.validate("12345678901"))
        // Ten emoji are ten code points even though they are twenty chars.
        val tenEmoji = "😀".repeat(10)
        assertEquals(MessagePolicy.Result.Valid(tenEmoji), p.validate(tenEmoji))
        assertEquals(MessagePolicy.Result.TooLong(11, 10), p.validate("😀".repeat(11)))
        assertEquals(2000, MessagePolicy.DEFAULT_MAX_LENGTH)
        assertThrows(IllegalArgumentException::class.java) { MessagePolicy(0) }
        assertThrows(IllegalArgumentException::class.java) { MessagePolicy(MessagePolicy.HARD_MAX_LENGTH + 1) }
    }

    // ---- identities ---------------------------------------------------------------------------

    @Test
    fun `a direct pair key is order-free, an index and never an identity`() {
        assertEquals(DirectPairKey.of(me, sara), DirectPairKey.of(sara, me))
        assertThrows(IllegalArgumentException::class.java) { DirectPairKey.of(me, me) }
        assertEquals(DirectPairKey.of(me, sara), DirectPairKey.fromStored(DirectPairKey.of(me, sara).value))
        assertThrows(IllegalArgumentException::class.java) { DirectPairKey.fromStored("noseparator") }
        assertThrows(IllegalArgumentException::class.java) { DirectPairKey.fromStored("too many separators here") }
        // The separator is a space, and visibly so. It was a literal NUL until Phase 16, which no
        // text column in PostgreSQL can hold, and which nobody could see while reading the source.
        assertTrue(DirectPairKey.of(me, sara).value.none { it == '\u0000' })
        assertEquals("${me.value} ${sara.value}", DirectPairKey.of(me, sara).value)
    }

    @Test
    fun `a pair key written before Phase 16 still opens, translated rather than refused`() {
        // The key is an index, derivable from the two ids at any time, so an old one is rewritten
        // instead of being allowed to condemn a working local store (docs/adr/0045).
        val legacy = "${me.value}\u0000${sara.value}"

        assertEquals(DirectPairKey.of(me, sara), DirectPairKey.fromStored(legacy))
        assertTrue(DirectPairKey.fromStored(legacy).value.none { it == '\u0000' })
        assertThrows(IllegalArgumentException::class.java) { ConversationId(" ") }
        assertThrows(IllegalArgumentException::class.java) { MessageId("") }
        assertThrows(IllegalArgumentException::class.java) { OperationId("") }
    }

    @Test
    fun `a conversation names a circle exactly when it is a circle conversation`() {
        Conversation(conv, ConversationKind.Circle, CircleId("c"), me, now)
        Conversation(conv, ConversationKind.Direct, null, me, now)
        assertThrows(IllegalArgumentException::class.java) { Conversation(conv, ConversationKind.Direct, CircleId("c"), me, now) }
        assertThrows(IllegalArgumentException::class.java) { Conversation(conv, ConversationKind.Circle, null, me, now) }
        assertFalse(Conversation(conv, ConversationKind.Direct, null, me, now, ConversationLifecycle.Closed(now)).isActive)
    }

    // ---- membership ---------------------------------------------------------------------------

    @Test
    fun `membership covers only its interval, leftAt accompanies a terminal state, and terminal states never leave`() {
        val m = ConversationMembership(conv, me, ConversationMembershipState.Active, now)
        assertFalse(m.covers(now.minusSeconds(1)))
        assertTrue(m.covers(now))
        assertTrue(m.covers(now.plusSeconds(999_999)))
        val left = m.copy(state = ConversationMembershipState.Left, leftAt = now.plusSeconds(60))
        assertTrue(left.covers(now.plusSeconds(59)))
        assertFalse(left.covers(now.plusSeconds(60)))
        assertThrows(IllegalArgumentException::class.java) { m.copy(state = ConversationMembershipState.Left) }
        assertThrows(IllegalArgumentException::class.java) { m.copy(leftAt = now) }
        assertThrows(IllegalArgumentException::class.java) { m.copy(state = ConversationMembershipState.Removed, leftAt = now.minusSeconds(1)) }
        val t = ConversationMembershipTransitions
        assertTrue(t.canTransition(ConversationMembershipState.Active, ConversationMembershipState.Left))
        assertTrue(t.canTransition(ConversationMembershipState.Active, ConversationMembershipState.Removed))
        assertFalse(t.canTransition(ConversationMembershipState.Left, ConversationMembershipState.Active))
        assertFalse(t.canTransition(ConversationMembershipState.Removed, ConversationMembershipState.Active))
        assertFalse(t.canTransition(ConversationMembershipState.Left, ConversationMembershipState.Removed))
    }

    // ---- message and record -------------------------------------------------------------------

    @Test
    fun `a message holds its invariants and a record assigns sequences deterministically`() {
        val base = Message(MessageId("m1"), conv, me, now, "hi", 0, OperationId("op1"))
        assertThrows(IllegalArgumentException::class.java) { base.copy(revision = 1) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(editedAt = now) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(reactions = listOf(Reaction(sara, "👍", now), Reaction(sara, "❤️", now))) }
        assertThrows(IllegalArgumentException::class.java) { Reaction(sara, "🦄", now) }
        assertThrows(IllegalArgumentException::class.java) { base.copy(body = "x".repeat(MessagePolicy.HARD_MAX_LENGTH + 1)) }
        assertTrue(base.copy(state = MessageState.DeletedBySender(now)).isDeleted)

        var record = ConversationRecord.empty(conv)
        record = record.append { seq -> base.copy(id = MessageId("a"), localSequence = seq) }
        record = record.append { seq -> base.copy(id = MessageId("b"), localSequence = seq) }
        assertEquals(listOf(0L, 1L), record.messages.map { it.localSequence })
        assertEquals(2L, record.nextLocalSequence)
        assertThrows(IllegalArgumentException::class.java) { record.copy(nextLocalSequence = 1) }
        assertThrows(IllegalArgumentException::class.java) { record.copy(messages = record.messages + base.copy(id = MessageId("a"), localSequence = 5)) }
        assertThrows(IllegalArgumentException::class.java) { ConversationRecord(conv, listOf(base.copy(conversationId = ConversationId("other"))), nextLocalSequence = 1) }
    }

    @Test
    fun `a printed message or draft never carries its words`() {
        val m = Message(MessageId("m1"), ConversationId("c1"), AccountId("acct_me"), now, "meet me at the station 🚉", 0, OperationId("op1"))
        assertFalse(m.toString().contains("station"))
        assertTrue(m.toString().contains("m1") && m.toString().contains("chars"))
        val d = Draft(ConversationId("c1"), "half a thought", now)
        assertFalse(d.toString().contains("thought"))
        // Equality is still by value.
        assertEquals(m, m.copy())
    }

    @Test
    fun `delivery states know which are settled and which failures are retryable`() {
        assertFalse(DeliveryState.AwaitingRemote.isSettled)
        assertTrue(DeliveryState.Sent(now).isSettled)
        assertTrue(DeliveryState.Delivered(now).isSettled)
        assertTrue(DeliveryState.Failed(FailureReason.Unavailable, now).retryable)
        assertTrue(DeliveryState.Failed(FailureReason.RateLimited, now).retryable)
        assertFalse(DeliveryState.Failed(FailureReason.Unauthorized, now).retryable)
        assertFalse(DeliveryState.Failed(FailureReason.Rejected, now).retryable)
        val retry = RetryPolicy(maxAttempts = 2)
        assertTrue(retry.canRetry(1, DeliveryState.Failed(FailureReason.Unavailable, now)))
        assertFalse(retry.canRetry(2, DeliveryState.Failed(FailureReason.Unavailable, now)))
        assertFalse(retry.canRetry(0, DeliveryState.Failed(FailureReason.Rejected, now)))
        assertFalse(retry.canRetry(0, DeliveryState.Sent(now)))
    }

    // ---- drafts, read state, organisation, labels, retention ------------------------------------

    @Test
    fun `drafts, read state and labels refuse what they must`() {
        assertThrows(IllegalArgumentException::class.java) { Draft(conv, "", now) }
        assertThrows(IllegalArgumentException::class.java) { Draft(conv, "x".repeat(MessagePolicy.HARD_MAX_LENGTH + 1), now) }
        assertThrows(IllegalArgumentException::class.java) { ConversationReadState(conv, -1, now) }
        assertThrows(IllegalArgumentException::class.java) { PersonLabel(sara, " ", now) }
        assertThrows(IllegalArgumentException::class.java) { PersonLabel(sara, " padded ", now) }
        assertThrows(IllegalArgumentException::class.java) { PersonLabel(sara, "x".repeat(PersonLabel.MAX_LENGTH + 1), now) }
        assertEquals("Sara", PersonLabel(sara, "Sara", now).label)
    }

    @Test
    fun `the index refuses duplicates and answers by identifier`() {
        val c = Conversation(conv, ConversationKind.Direct, null, me, now)
        val index = MessagingIndex(me).withConversation(c)
            .withMembership(ConversationMembership(conv, me, ConversationMembershipState.Active, now))
            .withMembership(ConversationMembership(conv, sara, ConversationMembershipState.Active, now))
        assertEquals(c, index.conversation(conv))
        assertEquals(2, index.membershipsOf(conv).size)
        assertEquals(ConversationOrganization(conv), index.organization(conv))
        assertThrows(IllegalArgumentException::class.java) { index.copy(conversations = index.conversations + c) }
        assertThrows(IllegalArgumentException::class.java) { index.copy(memberships = index.memberships + index.memberships.first()) }
        // Replacing keeps one record per key.
        val pinned = index.withOrganization(ConversationOrganization(conv, pinned = true, pinOrder = 1)).withOrganization(ConversationOrganization(conv, muted = true))
        assertEquals(1, pinned.organization.size)
        assertTrue(pinned.organization(conv).muted)
        assertFalse(pinned.organization(conv).pinned)
    }

    @Test
    fun `retention keeps the newest by sequence and refuses an impossible policy`() {
        val policy = MessagingRetentionPolicy(maxMessagesPerConversation = 2, maxMessagesTotal = 10)
        val base = Message(MessageId("m"), conv, me, now, "hi", 0, OperationId("op"))
        val kept = policy.trim(listOf(base.copy(id = MessageId("c"), localSequence = 2), base.copy(id = MessageId("a"), localSequence = 0), base.copy(id = MessageId("b"), localSequence = 1)), 2)
        assertEquals(listOf("b", "c"), kept.map { it.id.value })
        assertThrows(IllegalArgumentException::class.java) { MessagingRetentionPolicy(maxMessagesPerConversation = 0) }
        assertThrows(IllegalArgumentException::class.java) { MessagingRetentionPolicy(maxMessagesPerConversation = 10, maxMessagesTotal = 5) }
        assertEquals(200, MessagingRetentionPolicy.InitialDefaults.maxMessagesPerConversation)
        assertEquals(2000, MessagingRetentionPolicy.InitialDefaults.maxMessagesTotal)
        assertEquals(50, MessagingRetentionPolicy.InitialDefaults.maxDrafts)
        assertEquals(0, MessagingRetentionPolicy.InitialDefaults.terminalRetainMessages)
    }

    // ---- delivery transitions (docs/adr/0045) --------------------------------------------------

    private val sent = DeliveryState.Sent(now)
    private val delivered = DeliveryState.Delivered(now)
    private fun failed(reason: FailureReason = FailureReason.Unavailable) = DeliveryState.Failed(reason, now)

    @Test
    fun `a message reaches Sent only from a state that has not been sent`() {
        assertTrue(DeliveryTransitions.canTransition(DeliveryState.LocalPending, sent))
        assertTrue(DeliveryTransitions.canTransition(DeliveryState.AwaitingRemote, sent))
        // A failure goes back through LocalPending; it never jumps to Sent without a send.
        assertFalse(DeliveryTransitions.canTransition(failed(), sent))
        assertTrue(DeliveryTransitions.canTransition(failed(), DeliveryState.LocalPending))
    }

    @Test
    fun `Delivered is reachable only from Sent, because nobody receives what was never accepted`() {
        assertTrue(DeliveryTransitions.canTransition(sent, delivered))
        assertFalse(DeliveryTransitions.canTransition(DeliveryState.LocalPending, delivered))
        assertFalse(DeliveryTransitions.canTransition(DeliveryState.AwaitingRemote, delivered))
        assertFalse(DeliveryTransitions.canTransition(failed(), delivered))
    }

    @Test
    fun `neither settled state ever goes backwards`() {
        for (back in listOf(DeliveryState.LocalPending, DeliveryState.AwaitingRemote, failed())) {
            assertFalse("Sent -> $back", DeliveryTransitions.canTransition(sent, back))
            assertFalse("Delivered -> $back", DeliveryTransitions.canTransition(delivered, back))
        }
        // And a message the family has already seen does not become merely sent again.
        assertFalse(DeliveryTransitions.canTransition(delivered, sent))
    }

    @Test
    fun `re-applying the same kind of state is a no-op rather than an error`() {
        // A retried acknowledgement and a replayed queue entry are both ordinary.
        assertTrue(DeliveryTransitions.canTransition(sent, DeliveryState.Sent(now.plusSeconds(5))))
        assertTrue(DeliveryTransitions.canTransition(delivered, DeliveryState.Delivered(now.plusSeconds(5))))
        assertTrue(DeliveryTransitions.canTransition(failed(FailureReason.NoRemote), failed(FailureReason.RateLimited)))
    }

    @Test
    fun `advance keeps what it had when the move is refused`() {
        assertEquals(delivered, DeliveryTransitions.advance(sent, delivered))
        // An out-of-order DeliveredToOthers for a message the server never accepted changes nothing.
        assertEquals(DeliveryState.AwaitingRemote, DeliveryTransitions.advance(DeliveryState.AwaitingRemote, delivered))
        assertEquals(sent, DeliveryTransitions.advance(sent, failed()))
    }

    @Test
    fun `every state has a row, so a new one cannot arrive unconsidered`() {
        val kinds = listOf(
            DeliveryState.LocalPending, DeliveryState.AwaitingRemote, sent, delivered, failed()
        ).map { DeliveryTransitions.kindOf(it) }.toSet()
        assertEquals(DeliveryTransitions.Kind.entries.toSet(), kinds)
    }
}
