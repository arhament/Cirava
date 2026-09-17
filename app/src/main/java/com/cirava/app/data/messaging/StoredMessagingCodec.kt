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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.time.DateTimeException
import java.time.Instant

/** Thrown for any byte sequence that is not exactly a valid record. The caller fails closed. */
class StoredMessagingCorruptException(cause: Throwable? = null) : Exception("Stored messaging record failed decoding", cause)

/**
 * Plaintext serialisation of the two messaging records, applied before encryption.
 * Hand-rolled and versioned like every other Cirava codec: every deviation rejects the
 * whole record, every count is bounded, every string is length-bounded, and a body can
 * never exceed [MessagePolicy.HARD_MAX_LENGTH] (docs/adr/0029). `writeUTF` limits a
 * string to 65535 bytes, which a 10 000-code-point body always fits.
 */
internal object StoredMessagingCodec {

    const val VERSION: Byte = 1
    const val MAX_RECORDS = 10_000
    private const val MAX_ID_LENGTH = 200

    // ---- index --------------------------------------------------------------------------------

    fun encodeIndex(index: MessagingIndex): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeUTF(index.owner.value)
            out.writeInt(index.conversations.size)
            index.conversations.forEach { c ->
                out.writeUTF(c.id.value)
                out.writeByte(c.kind.ordinal)
                out.writeOptionalString(c.circleId?.value)
                out.writeUTF(c.createdBy.value)
                out.writeInstant(c.createdAt)
                when (val l = c.lifecycle) {
                    ConversationLifecycle.Active -> out.writeByte(0)
                    is ConversationLifecycle.Closed -> { out.writeByte(1); out.writeInstant(l.at) }
                }
            }
            out.writeInt(index.memberships.size)
            index.memberships.forEach { m ->
                out.writeUTF(m.conversationId.value)
                out.writeUTF(m.accountId.value)
                out.writeByte(m.state.ordinal)
                out.writeInstant(m.joinedAt)
                out.writeOptionalInstant(m.leftAt)
            }
            out.writeInt(index.readStates.size)
            index.readStates.forEach { r ->
                out.writeUTF(r.conversationId.value)
                out.writeLong(r.lastReadSequence)
                out.writeInstant(r.updatedAt)
            }
            out.writeInt(index.organization.size)
            index.organization.forEach { o ->
                out.writeUTF(o.conversationId.value)
                out.writeBoolean(o.pinned)
                out.writeInt(o.pinOrder)
                out.writeBoolean(o.muted)
                out.writeBoolean(o.archived)
            }
            out.writeInt(index.drafts.size)
            index.drafts.forEach { d ->
                out.writeUTF(d.conversationId.value)
                out.writeUTF(d.text)
                out.writeInstant(d.updatedAt)
            }
            out.writeInt(index.labels.size)
            index.labels.forEach { l ->
                out.writeUTF(l.accountId.value)
                out.writeUTF(l.label)
                out.writeInstant(l.updatedAt)
            }
            out.writeBoolean(index.preferences.shareReadReceipts)
            out.writeOptionalString(index.cursor?.value)
            out.writeInt(index.directIndex.size)
            index.directIndex.forEach { (k, v) -> out.writeUTF(k.value); out.writeUTF(v.value) }
            out.writeInt(index.circleIndex.size)
            index.circleIndex.forEach { (k, v) -> out.writeUTF(k.value); out.writeUTF(v.value) }
        }
        return bytes.toByteArray()
    }

    fun decodeIndex(bytes: ByteArray): MessagingIndex = decoding {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION) corrupt("Unsupported stored messaging index version $version")
            val owner = AccountId(input.readId())
            val conversations = input.readList { _ ->
                val id = ConversationId(input.readId())
                val kind = ConversationKind.entries.getOrNull(input.readByte().toInt()) ?: corrupt("Unknown conversation kind")
                val circleId = input.readOptionalString()?.let(::CircleId)
                val createdBy = AccountId(input.readId())
                val createdAt = input.readInstant()
                val lifecycle = when (input.readByte().toInt()) {
                    0 -> ConversationLifecycle.Active
                    1 -> ConversationLifecycle.Closed(input.readInstant())
                    else -> corrupt("Unknown lifecycle")
                }
                Conversation(id, kind, circleId, createdBy, createdAt, lifecycle)
            }
            val memberships = input.readList { _ ->
                val conversationId = ConversationId(input.readId())
                val accountId = AccountId(input.readId())
                val state = ConversationMembershipState.entries.getOrNull(input.readByte().toInt()) ?: corrupt("Unknown membership state")
                ConversationMembership(conversationId, accountId, state, input.readInstant(), input.readOptionalInstant())
            }
            val readStates = input.readList { _ -> ConversationReadState(ConversationId(input.readId()), input.readLong(), input.readInstant()) }
            val organization = input.readList { _ ->
                ConversationOrganization(ConversationId(input.readId()), input.readFlag(), input.readInt(), input.readFlag(), input.readFlag())
            }
            val drafts = input.readList { _ -> Draft(ConversationId(input.readId()), input.readBody(), input.readInstant()) }
            val labels = input.readList { _ -> PersonLabel(AccountId(input.readId()), input.readUTF(), input.readInstant()) }
            val preferences = MessagingPreferences(shareReadReceipts = input.readFlag())
            val cursor = input.readOptionalString()?.let(::MessagingSyncCursor)
            val direct = input.readList { _ -> DirectPairKey.fromStored(input.readUTF()) to ConversationId(input.readId()) }.toMap()
            val circle = input.readList { _ -> CircleId(input.readId()) to ConversationId(input.readId()) }.toMap()
            if (input.read() != -1) corrupt("Trailing bytes")
            MessagingIndex(owner, conversations, memberships, readStates, organization, drafts, labels, preferences, cursor, direct, circle)
        }
    }

    // ---- conversation -------------------------------------------------------------------------

    fun encodeConversation(record: ConversationRecord): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION.toInt())
            out.writeUTF(record.conversationId.value)
            out.writeLong(record.nextLocalSequence)
            out.writeInt(record.messages.size)
            record.messages.forEach { m ->
                out.writeUTF(m.id.value)
                out.writeUTF(m.senderId.value)
                out.writeInstant(m.createdAt)
                out.writeUTF(m.body)
                out.writeLong(m.localSequence)
                out.writeUTF(m.operationId.value)
                when (val s = m.state) {
                    MessageState.Active -> out.writeByte(0)
                    is MessageState.DeletedBySender -> { out.writeByte(1); out.writeInstant(s.at) }
                }
                out.writeDelivery(m.delivery)
                out.writeInt(m.retryCount)
                out.writeInt(m.revision)
                out.writeOptionalInstant(m.editedAt)
                out.writeInt(m.reactions.size)
                m.reactions.forEach { r -> out.writeUTF(r.accountId.value); out.writeUTF(r.emoji); out.writeInstant(r.createdAt) }
                out.writeOptionalLong(m.serverSequence)
                out.writeOptionalInstant(m.serverCreatedAt)
            }
            out.writeInt(record.hidden.size)
            record.hidden.forEach { out.writeUTF(it.value) }
            out.writeInt(record.outbox.size)
            record.outbox.forEach { op ->
                out.writeUTF(op.operationId.value)
                out.writeUTF(op.messageId.value)
                out.writeInstant(op.createdAt)
                out.writeDelivery(op.delivery)
                out.writeInt(op.retryCount)
                when (op) {
                    is PendingOperation.Edit -> { out.writeByte(0); out.writeInt(op.revision); out.writeUTF(op.body) }
                    is PendingOperation.DeleteForEveryone -> out.writeByte(1)
                    is PendingOperation.React -> { out.writeByte(2); out.writeOptionalString(op.emoji) }
                    is PendingOperation.ReadReceipt -> out.writeByte(3)
                }
            }
            out.writeInt(record.receipts.size)
            record.receipts.forEach { r -> out.writeUTF(r.accountId.value); out.writeLong(r.upToSequence); out.writeInstant(r.at) }
        }
        return bytes.toByteArray()
    }

    fun decodeConversation(bytes: ByteArray): ConversationRecord = decoding {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            if (version != VERSION) corrupt("Unsupported stored conversation version $version")
            val conversationId = ConversationId(input.readId())
            val next = input.readLong()
            val messages = input.readList { _ ->
                val id = MessageId(input.readId())
                val sender = AccountId(input.readId())
                val createdAt = input.readInstant()
                val body = input.readBody()
                val sequence = input.readLong()
                val operationId = OperationId(input.readId())
                val state = when (input.readByte().toInt()) {
                    0 -> MessageState.Active
                    1 -> MessageState.DeletedBySender(input.readInstant())
                    else -> corrupt("Unknown message state")
                }
                val delivery = input.readDelivery()
                val retry = input.readInt()
                val revision = input.readInt()
                val editedAt = input.readOptionalInstant()
                val reactions = input.readList { _ -> Reaction(AccountId(input.readId()), input.readUTF(), input.readInstant()) }
                val serverSequence = input.readOptionalLong()
                val serverCreatedAt = input.readOptionalInstant()
                Message(id, conversationId, sender, createdAt, body, sequence, operationId, state, delivery, retry, revision, editedAt, reactions, serverSequence, serverCreatedAt)
            }
            val hidden = input.readList { _ -> MessageId(input.readId()) }.toSet()
            val outbox = input.readList { _ ->
                val operationId = OperationId(input.readId())
                val messageId = MessageId(input.readId())
                val createdAt = input.readInstant()
                val delivery = input.readDelivery()
                val retry = input.readInt()
                when (input.readByte().toInt()) {
                    0 -> PendingOperation.Edit(operationId, messageId, createdAt, input.readInt(), input.readBody(), delivery, retry)
                    1 -> PendingOperation.DeleteForEveryone(operationId, messageId, createdAt, delivery, retry)
                    2 -> PendingOperation.React(operationId, messageId, createdAt, input.readOptionalString(), delivery, retry)
                    3 -> PendingOperation.ReadReceipt(operationId, messageId, createdAt, delivery, retry)
                    else -> corrupt("Unknown operation")
                }
            }
            val receipts = input.readList { _ -> RemoteReadReceipt(AccountId(input.readId()), input.readLong(), input.readInstant()) }
            if (input.read() != -1) corrupt("Trailing bytes")
            ConversationRecord(conversationId, messages, hidden, outbox, next, receipts)
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    private inline fun <T> decoding(block: () -> T): T = try {
        block()
    } catch (e: StoredMessagingCorruptException) {
        throw e
    } catch (e: EOFException) {
        throw StoredMessagingCorruptException(e)
    } catch (e: UTFDataFormatException) {
        throw StoredMessagingCorruptException(e)
    } catch (e: IOException) {
        throw StoredMessagingCorruptException(e)
    } catch (e: IllegalArgumentException) {
        throw StoredMessagingCorruptException(e)
    } catch (e: IllegalStateException) {
        throw StoredMessagingCorruptException(e)
    } catch (e: DateTimeException) {
        throw StoredMessagingCorruptException(e)
    }

    private fun corrupt(why: String): Nothing = throw StoredMessagingCorruptException(IllegalStateException(why))

    private inline fun <T> DataInputStream.readList(read: (Int) -> T): List<T> {
        val count = readInt()
        if (count < 0 || count > MAX_RECORDS) corrupt("Implausible count")
        return List(count, read)
    }

    /** `readBoolean` accepts any non-zero byte; a stored flag is exactly 0 or 1 or the record is not ours. */
    private fun DataInputStream.readFlag(): Boolean = when (readByte().toInt()) {
        0 -> false
        1 -> true
        else -> corrupt("Malformed flag")
    }

    private fun DataInputStream.readId(): String = readUTF().also { if (it.isBlank() || it.length > MAX_ID_LENGTH) corrupt("Implausible identifier") }
    private fun DataInputStream.readBody(): String = readUTF().also { if (it.length > MessagePolicy.HARD_MAX_LENGTH) corrupt("Body over the hard maximum") }

    private fun DataOutputStream.writeInstant(instant: Instant) = writeLong(instant.toEpochMilli())
    private fun DataInputStream.readInstant(): Instant = Instant.ofEpochMilli(readLong())
    private fun DataOutputStream.writeOptionalInstant(instant: Instant?) { writeBoolean(instant != null); instant?.let { writeLong(it.toEpochMilli()) } }
    private fun DataInputStream.readOptionalInstant(): Instant? = if (readFlag()) Instant.ofEpochMilli(readLong()) else null
    private fun DataOutputStream.writeOptionalLong(value: Long?) { writeBoolean(value != null); value?.let(::writeLong) }
    private fun DataInputStream.readOptionalLong(): Long? = if (readFlag()) readLong() else null
    private fun DataOutputStream.writeOptionalString(value: String?) { writeBoolean(value != null); value?.let(::writeUTF) }
    private fun DataInputStream.readOptionalString(): String? = if (readFlag()) readUTF() else null

    private fun DataOutputStream.writeDelivery(d: DeliveryState) = when (d) {
        DeliveryState.LocalPending -> writeByte(0)
        DeliveryState.AwaitingRemote -> writeByte(1)
        is DeliveryState.Sent -> { writeByte(2); writeInstant(d.at) }
        is DeliveryState.Delivered -> { writeByte(3); writeInstant(d.at) }
        is DeliveryState.Failed -> { writeByte(4); writeByte(d.reason.ordinal); writeInstant(d.at) }
    }

    private fun DataInputStream.readDelivery(): DeliveryState = when (readByte().toInt()) {
        0 -> DeliveryState.LocalPending
        1 -> DeliveryState.AwaitingRemote
        2 -> DeliveryState.Sent(readInstant())
        3 -> DeliveryState.Delivered(readInstant())
        4 -> DeliveryState.Failed(FailureReason.entries.getOrNull(readByte().toInt()) ?: corrupt("Unknown failure reason"), readInstant())
        else -> corrupt("Unknown delivery state")
    }
}
