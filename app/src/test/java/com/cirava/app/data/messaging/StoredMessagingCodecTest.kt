package com.cirava.app.data.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.app.domain.messaging.ConversationOrganization
import com.cirava.app.domain.messaging.ConversationReadState
import com.cirava.app.domain.messaging.ConversationRecord
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.DirectPairKey
import com.cirava.app.domain.messaging.Draft
import com.cirava.app.domain.messaging.FailureReason
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessageState
import com.cirava.app.domain.messaging.MessagingIndex
import com.cirava.app.domain.messaging.MessagingPreferences
import com.cirava.app.domain.messaging.MessagingSyncCursor
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.PendingOperation
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.Reaction
import com.cirava.app.domain.messaging.RemoteReadReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.Instant

/**
 * The persisted layout of both messaging records (docs/adr/0029): exact round trips,
 * every deviation rejected whole, every count and length bounded, and the index never
 * carrying a message body.
 */
class StoredMessagingCodecTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val family = CircleId("c1")
    private val circleConv = ConversationId("conv_circle")
    private val directConv = ConversationId("conv_direct")

    private val fullIndex = MessagingIndex(
        owner = me,
        conversations = listOf(
            Conversation(circleConv, ConversationKind.Circle, family, me, now.minusSeconds(3600)),
            Conversation(directConv, ConversationKind.Direct, null, sara, now.minusSeconds(1800), ConversationLifecycle.Closed(now.minusSeconds(60)))
        ),
        memberships = listOf(
            ConversationMembership(circleConv, me, ConversationMembershipState.Active, now.minusSeconds(3600)),
            ConversationMembership(circleConv, sara, ConversationMembershipState.Removed, now.minusSeconds(3000), now.minusSeconds(100)),
            ConversationMembership(directConv, me, ConversationMembershipState.Left, now.minusSeconds(1800), now.minusSeconds(60))
        ),
        readStates = listOf(ConversationReadState(circleConv, 41, now.minusSeconds(5))),
        organization = listOf(ConversationOrganization(circleConv, pinned = true, pinOrder = 2, muted = true, archived = false), ConversationOrganization(directConv, archived = true)),
        drafts = listOf(Draft(circleConv, "on my way — 5 min 🚗", now.minusSeconds(2))),
        labels = listOf(PersonLabel(sara, "Sara (mum)", now.minusSeconds(9000))),
        preferences = MessagingPreferences(shareReadReceipts = true),
        cursor = MessagingSyncCursor("cursor-77"),
        directIndex = mapOf(DirectPairKey.of(me, sara) to directConv),
        circleIndex = mapOf(family to circleConv)
    )

    private val fullRecord = ConversationRecord(
        conversationId = circleConv,
        messages = listOf(
            Message(MessageId("m1"), circleConv, sara, now.minusSeconds(600), "Where are you? 👀", 0, OperationId("op1"),
                delivery = DeliveryState.Delivered(now.minusSeconds(599)), reactions = listOf(Reaction(me, "👍", now.minusSeconds(500))), serverSequence = 10, serverCreatedAt = now.minusSeconds(599)),
            Message(MessageId("m2"), circleConv, me, now.minusSeconds(300), "Leaving now\nback by 8", 1, OperationId("op2"), delivery = DeliveryState.AwaitingRemote),
            Message(MessageId("m3"), circleConv, me, now.minusSeconds(200), "typo fixed", 2, OperationId("op3"), delivery = DeliveryState.Sent(now.minusSeconds(199)), revision = 1, editedAt = now.minusSeconds(100)),
            Message(MessageId("m4"), circleConv, me, now.minusSeconds(120), "", 3, OperationId("op4"), state = MessageState.DeletedBySender(now.minusSeconds(110)), delivery = DeliveryState.Failed(FailureReason.RateLimited, now.minusSeconds(115)), retryCount = 2),
            Message(MessageId("m5"), circleConv, me, now.minusSeconds(10), "pending", 4, OperationId("op5"), delivery = DeliveryState.LocalPending)
        ),
        hidden = setOf(MessageId("m1")),
        outbox = listOf(
            PendingOperation.Edit(OperationId("e1"), MessageId("m3"), now.minusSeconds(100), 1, "typo fixed"),
            PendingOperation.DeleteForEveryone(OperationId("d1"), MessageId("m4"), now.minusSeconds(110), DeliveryState.Failed(FailureReason.Unavailable, now.minusSeconds(105)), 1),
            PendingOperation.React(OperationId("r1"), MessageId("m1"), now.minusSeconds(500), "👍"),
            PendingOperation.React(OperationId("r2"), MessageId("m1"), now.minusSeconds(400), null),
            PendingOperation.ReadReceipt(OperationId("rr1"), MessageId("m1"), now.minusSeconds(5))
        ),
        nextLocalSequence = 5,
        receipts = listOf(RemoteReadReceipt(sara, 2, now.minusSeconds(50)))
    )

    // ---- round trips -----------------------------------------------------------------------------

    @Test
    fun `the index round-trips exactly, including the empty one`() {
        assertEquals(fullIndex, StoredMessagingCodec.decodeIndex(StoredMessagingCodec.encodeIndex(fullIndex)))
        val empty = MessagingIndex(me)
        assertEquals(empty, StoredMessagingCodec.decodeIndex(StoredMessagingCodec.encodeIndex(empty)))
    }

    @Test
    fun `a conversation record round-trips exactly, including the empty one`() {
        assertEquals(fullRecord, StoredMessagingCodec.decodeConversation(StoredMessagingCodec.encodeConversation(fullRecord)))
        val empty = ConversationRecord.empty(directConv)
        assertEquals(empty, StoredMessagingCodec.decodeConversation(StoredMessagingCodec.encodeConversation(empty)))
    }

    @Test
    fun `encoding is deterministic and the index never carries a message body`() {
        assertTrue(StoredMessagingCodec.encodeIndex(fullIndex).contentEquals(StoredMessagingCodec.encodeIndex(fullIndex)))
        assertTrue(StoredMessagingCodec.encodeConversation(fullRecord).contentEquals(StoredMessagingCodec.encodeConversation(fullRecord)))
        val index = String(StoredMessagingCodec.encodeIndex(fullIndex), Charsets.UTF_8)
        // The layout has no field for a body; only the owner's own unsent draft lives here.
        assertFalse(index.contains("Where are you"))
        assertFalse(index.contains("Leaving now"))
        assertTrue(index.contains("on my way"))
    }

    // ---- rejection ---------------------------------------------------------------------------------

    @Test
    fun `an index with a wrong version, truncation, trailing bytes, a bad ordinal or a flipped byte is corrupt or different, never silently the same`() {
        val bytes = StoredMessagingCodec.encodeIndex(fullIndex)
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(byteArrayOf()) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(bytes.copyOf().also { it[0] = 2 }) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(bytes.copyOf(bytes.size - 1)) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(bytes + byteArrayOf(0)) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(bytes.copyOf(20)) }
        // Conversation kind byte follows the first conversation id.
        val kindAt = indexOf(bytes, utf("conv_circle")) + utf("conv_circle").size
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(bytes.copyOf().also { it[kindAt] = 9 }) }
        var rejected = 0
        for (i in 1 until bytes.size step 3) {
            val flipped = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x55).toByte() }
            val decoded = runCatching { StoredMessagingCodec.decodeIndex(flipped) }
            if (decoded.isFailure) {
                assertTrue("only the corrupt exception at $i: ${decoded.exceptionOrNull()}", decoded.exceptionOrNull() is StoredMessagingCorruptException)
                rejected += 1
            } else assertFalse("byte $i", decoded.getOrThrow() == fullIndex)
        }
        assertTrue(rejected > 0)
    }

    @Test
    fun `a conversation record with a wrong version, truncation, trailing bytes, a bad delivery or a flipped byte is corrupt or different`() {
        val bytes = StoredMessagingCodec.encodeConversation(fullRecord)
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(byteArrayOf()) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(bytes.copyOf().also { it[0] = 0 }) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(bytes.copyOf(bytes.size - 1)) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(bytes + byteArrayOf(0)) }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(bytes.copyOf(40)) }
        var rejected = 0
        for (i in 1 until bytes.size step 3) {
            val flipped = bytes.copyOf().also { it[i] = (it[i].toInt() xor 0x55).toByte() }
            val decoded = runCatching { StoredMessagingCodec.decodeConversation(flipped) }
            if (decoded.isFailure) {
                assertTrue("only the corrupt exception at $i: ${decoded.exceptionOrNull()}", decoded.exceptionOrNull() is StoredMessagingCorruptException)
                rejected += 1
            } else assertFalse("byte $i", decoded.getOrThrow() == fullRecord)
        }
        assertTrue(rejected > 0)
    }

    @Test
    fun `the record's own invariants are rejected as corrupt, not thrown raw`() {
        // A message whose sequence is ahead of the counter: the model refuses it, the codec reports corruption.
        val bytes = StoredMessagingCodec.encodeConversation(fullRecord)
        val counterAt = indexOf(bytes, utf("conv_circle")) + utf("conv_circle").size
        val behind = bytes.copyOf().also { for (k in 0 until 8) it[counterAt + k] = 0 }
        val failure = assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(behind) }
        assertTrue(failure.cause is IllegalArgumentException)
        // A duplicated membership in the index likewise: the codec reads it, the model refuses it, the caller sees Corrupt.
        val indexBytes = StoredMessagingCodec.encodeIndex(fullIndex)
        val membershipsCountAt = indexOf(indexBytes, utf("conv_circle") + utf("acct_me")) - 4
        val one = fullIndex.copy(memberships = fullIndex.memberships.take(1))
        val oneBytes = StoredMessagingCodec.encodeIndex(one)
        val oneCountAt = indexOf(oneBytes, utf("conv_circle") + utf("acct_me")) - 4
        assertEquals(1, oneBytes[oneCountAt + 3].toInt())
        val first = oneBytes.copyOfRange(oneCountAt + 4, indexOf(oneBytes, utf("conv_circle") + utf("acct_me")) + utf("conv_circle").size + utf("acct_me").size + 1 + 8 + 1)
        val twice = oneBytes.copyOfRange(0, oneCountAt) + byteArrayOf(0, 0, 0, 2) + first + first + oneBytes.copyOfRange(oneCountAt + 4 + first.size, oneBytes.size)
        val dupFailure = assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(twice) }
        assertTrue(dupFailure.cause is IllegalArgumentException)
        assertTrue(membershipsCountAt > 0)
    }

    @Test
    fun `an implausible count and an oversized body are refused before anything is allocated`() {
        // Counts: a conversation record claiming more messages than the bound.
        val bytes = StoredMessagingCodec.encodeConversation(fullRecord)
        val countAt = indexOf(bytes, utf("conv_circle")) + utf("conv_circle").size + 8
        val huge = bytes.copyOf().also { it[countAt] = 0x7F; it[countAt + 1] = -1; it[countAt + 2] = -1; it[countAt + 3] = -1 }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(huge) }
        val negative = bytes.copyOf().also { it[countAt] = -1; it[countAt + 1] = -1; it[countAt + 2] = -1; it[countAt + 3] = -1 }
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(negative) }
        val overBound = bytes.copyOf().also { it[countAt] = 0; it[countAt + 1] = 0; it[countAt + 2] = 0x27; it[countAt + 3] = 0x11 } // 10 001
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(overBound) }

        // Body: the model never produces one over the hard maximum, so splice one in where a marker body sat.
        val marker = "BODYMARK"
        val record = ConversationRecord(directConv, listOf(Message(MessageId("x"), directConv, me, now, marker, 0, OperationId("ox"))), nextLocalSequence = 1)
        val encoded = StoredMessagingCodec.encodeConversation(record)
        val at = indexOf(encoded, utf(marker))
        val oversized = encoded.copyOfRange(0, at) + utf("a".repeat(MessagePolicy.HARD_MAX_LENGTH + 1)) + encoded.copyOfRange(at + utf(marker).size, encoded.size)
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(oversized) }
        val atMax = encoded.copyOfRange(0, at) + utf("a".repeat(MessagePolicy.HARD_MAX_LENGTH)) + encoded.copyOfRange(at + utf(marker).size, encoded.size)
        assertEquals(MessagePolicy.HARD_MAX_LENGTH, StoredMessagingCodec.decodeConversation(atMax).messages.single().body.length)

        // A blank identifier is not an identifier.
        val blankId = encoded.copyOfRange(0, indexOf(encoded, utf("x"))) + utf(" ") + encoded.copyOfRange(indexOf(encoded, utf("x")) + utf("x").size, encoded.size)
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeConversation(blankId) }
    }

    @Test
    fun `an index whose direct key is not a pair is corrupt`() {
        val index = MessagingIndex(me, directIndex = mapOf(DirectPairKey.of(me, sara) to directConv), conversations = listOf(Conversation(directConv, ConversationKind.Direct, null, me, now)))
        val bytes = StoredMessagingCodec.encodeIndex(index)
        val key = DirectPairKey.of(me, sara).value
        val at = indexOf(bytes, utf(key))
        val broken = bytes.copyOfRange(0, at) + utf("acct_me") + bytes.copyOfRange(at + utf(key).size, bytes.size)
        assertThrows(StoredMessagingCorruptException::class.java) { StoredMessagingCodec.decodeIndex(broken) }
    }

    // ---- helpers ------------------------------------------------------------------------------------

    /** `writeUTF` bytes: a two-byte length then modified UTF-8. */
    private fun utf(s: String): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).writeUTF(s) }.toByteArray()

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        throw AssertionError("needle not found")
    }
}
