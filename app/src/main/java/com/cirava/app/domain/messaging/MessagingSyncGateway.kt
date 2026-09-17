package com.cirava.app.domain.messaging

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * One change offered to the backend. Its [operationId] is what makes a retry safe: a
 * server that has applied it answers [SyncAck.Duplicate], never a second message.
 */
sealed interface SendOperation {
    val operationId: OperationId
    val conversationId: ConversationId
    val senderId: AccountId
    val clientCreatedAt: Instant

    data class SendMessage(
        override val operationId: OperationId,
        override val conversationId: ConversationId,
        override val senderId: AccountId,
        override val clientCreatedAt: Instant,
        val messageId: MessageId,
        val body: String
    ) : SendOperation

    data class FollowUp(
        override val operationId: OperationId,
        override val conversationId: ConversationId,
        override val senderId: AccountId,
        override val clientCreatedAt: Instant,
        val operation: PendingOperation
    ) : SendOperation
}

/** The backend's answer to one operation. Only [Accepted] may move a delivery state forward. */
sealed interface SyncAck {
    data class Accepted(val serverMessageId: String?, val serverSequence: Long?, val serverCreatedAt: Instant) : SyncAck

    /** Already applied under this operation id. Treated as accepted, with whatever facts came the first time. */
    data class Duplicate(val serverSequence: Long?, val serverCreatedAt: Instant?) : SyncAck
    data class Rejected(val reason: FailureReason) : SyncAck
    data object Unauthorized : SyncAck

    /** The backend could not be reached. Retryable; nothing is assumed. */
    data object Unavailable : SyncAck
}

/** One thing that happened elsewhere, in the backend's order. Bodies travel here and nowhere else. */
sealed interface RemoteChange {
    val conversationId: ConversationId
    val serverSequence: Long
    val serverCreatedAt: Instant

    data class NewMessage(
        override val conversationId: ConversationId,
        override val serverSequence: Long,
        override val serverCreatedAt: Instant,
        val messageId: MessageId,
        val operationId: OperationId,
        val senderId: AccountId,
        val body: String
    ) : RemoteChange

    data class Edited(
        override val conversationId: ConversationId, override val serverSequence: Long, override val serverCreatedAt: Instant,
        val messageId: MessageId, val revision: Int, val body: String
    ) : RemoteChange

    data class Deleted(
        override val conversationId: ConversationId, override val serverSequence: Long, override val serverCreatedAt: Instant,
        val messageId: MessageId
    ) : RemoteChange

    data class Reacted(
        override val conversationId: ConversationId, override val serverSequence: Long, override val serverCreatedAt: Instant,
        val messageId: MessageId, val accountId: AccountId, val emoji: String?
    ) : RemoteChange

    data class Read(
        override val conversationId: ConversationId, override val serverSequence: Long, override val serverCreatedAt: Instant,
        val accountId: AccountId, val upToMessageId: MessageId
    ) : RemoteChange

    /** The backend's acknowledgement that a send of ours reached the other side. */
    data class DeliveredToOthers(
        override val conversationId: ConversationId, override val serverSequence: Long, override val serverCreatedAt: Instant,
        val messageId: MessageId
    ) : RemoteChange
}

data class RemoteBatch(val changes: List<RemoteChange>, val nextCursor: MessagingSyncCursor?)

/**
 * The boundary a backend fills in: carrying this phone's operations out, and other
 * people's changes in, with the server's identifiers, sequence and time. **No
 * implementation and no binding on this build** — there is no server and no push
 * (docs/adr/0030). A deterministic double exists for tests and nothing else; nothing
 * on this phone simulates the other side for a person.
 */
interface MessagingSyncGateway {
    suspend fun send(operation: SendOperation): SyncAck
    suspend fun pull(cursor: MessagingSyncCursor?): RemoteBatch
    suspend fun acknowledge(messageIds: Set<MessageId>)
}

/**
 * A push channel that hands remote batches to the app while it runs. Interface only,
 * unbound: FCM or anything else is a platform decision for the backend phase.
 */
interface RemoteMessagingDelivery {
    fun batches(): kotlinx.coroutines.flow.Flow<RemoteBatch>
}
