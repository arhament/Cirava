package com.cirava.app.domain.messaging

import com.cirava.app.domain.circle.CircleId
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

data class RemoteBatch(
    val changes: List<RemoteChange>,
    val nextCursor: MessagingSyncCursor?,
    /**
     * The conversations the server says this account may see, as the pull listed them. A phone that
     * signs in fresh (or a second app on the same phone) knows none of them; without these, every
     * change below would be for a conversation it has never heard of and would be dropped.
     */
    val conversations: List<RemoteConversation> = emptyList()
)

/** A conversation as the server lists it, with the membership intervals this reader may know. */
data class RemoteConversation(
    val id: ConversationId,
    val kind: ConversationKind,
    val circleId: CircleId?,
    val createdBy: AccountId,
    val createdAt: Instant,
    val closedAt: Instant?,
    val members: List<ConversationMembership>
)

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

    /**
     * Opens — or finds — the circle's one conversation **on the server**, and returns the id the
     * server uses for it.
     *
     * This exists because its absence was a defect, not a simplification. The server has always
     * exposed `POST /v1/circles/{circleId}/conversation`, and nothing in the app ever called it, so
     * `MessagingService` minted a local `ConversationId` the server had never heard of and every
     * message sent into that conversation was correctly refused with `ConversationUnavailable`.
     * Circle messaging from a phone had therefore never worked end to end. Found by the Phase 17
     * offline gate, which could prove steps 1–5 and then could not send anything at all.
     *
     * The server owns conversation identity, so this is the one messaging operation that cannot be
     * queued offline: there is no correct local answer to "what is this conversation called".
     */
    suspend fun openCircleConversation(circleId: CircleId): ConversationHandle

    /** The same, for the one direct conversation with [other]. Created by the server on first ask. */
    suspend fun openDirectConversation(other: AccountId): ConversationHandle
}

/**
 * What the server said a conversation is. [serverId] is authoritative and replaces whatever the
 * phone would have guessed.
 */
sealed interface ConversationHandle {
    data class Open(val serverId: ConversationId, val createdAt: Instant, val lastSequence: Long) : ConversationHandle

    /** No route to the server. The caller must not invent an id; an existing conversation still works. */
    data object Offline : ConversationHandle

    /** The server refused — not a member, circle dissolved, session ended. Carries its own reason. */
    data class Refused(val error: MessagingError) : ConversationHandle
}

/**
 * A push channel that hands remote batches to the app while it runs. Interface only,
 * unbound: FCM or anything else is a platform decision for the backend phase.
 */
interface RemoteMessagingDelivery {
    fun batches(): kotlinx.coroutines.flow.Flow<RemoteBatch>
}
