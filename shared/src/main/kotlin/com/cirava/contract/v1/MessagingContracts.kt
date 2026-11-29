package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Messaging over Cirava's own API (docs/adr/0045).
 *
 * This wire carries message **bodies**, which makes it the most sensitive one in the product
 * after authentication. Three rules shape everything below:
 *
 *  1. **The server owns order and identity.** Every message carries the sequence the server
 *     assigned it in its conversation, and that is the only order anybody renders by. Device
 *     clocks are recorded, never trusted to sort.
 *  2. **The client's own ids travel with it.** `clientMessageId` and `operationId` are the
 *     device's, and the server keys idempotency on them, so a retry after a lost response is
 *     answered with the message that already exists rather than a second one.
 *  3. **Bodies live here and in the sync page, and nowhere else.** No notification payload, no
 *     realtime frame and no outbox row carries one. A realtime frame says *which* conversation
 *     changed; the phone then reads it from here, authorised.
 *
 * Cirava does **not** claim end-to-end encryption. The transport is TLS and the server can read
 * message bodies in order to store, order and deliver them. Saying otherwise would be the one
 * lie this product cannot afford, so it is written here rather than left to be assumed.
 */
@Serializable
data class ConversationDto(
    val conversationId: String,
    /** [ConversationKinds]. */
    val kind: String,
    /** Set exactly for a circle conversation. */
    val circleId: String? = null,
    val createdBy: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** [ConversationLifecycles]. */
    val lifecycle: String,
    @Serializable(InstantIso::class) val closedAt: Instant? = null,
    /** The highest sequence the server has assigned in this conversation: the sync cursor's target. */
    val lastSequence: Long,
    /** The members this reader is allowed to know about — for a circle conversation, the circle's. */
    val members: List<ConversationMemberDto> = emptyList(),
    /**
     * How far **this reader** has read, as a message id rather than a sequence: a sequence would be
     * ambiguous between a device's local order and the server's, and the two must never be compared.
     */
    val myLastReadMessageId: String? = null
)

@Serializable
data class ConversationMemberDto(
    val accountId: String,
    /** [ConversationMemberStates]. */
    val state: String,
    /**
     * When this interval began. The join-forward boundary: a message created before it is never
     * shown to this member, and a rejoin is a new interval rather than a backdated one.
     */
    @Serializable(InstantIso::class) val joinedAt: Instant,
    @Serializable(InstantIso::class) val leftAt: Instant? = null,
    /**
     * How far this member has read, when they chose to share that. Absent means either "not read"
     * or "not telling", and the two are deliberately indistinguishable from outside.
     */
    val lastReadMessageId: String? = null
)

@Serializable
data class MessageDto(
    /** The id the sending device generated. The server stores it and never replaces it. */
    val messageId: String,
    val conversationId: String,
    val senderId: String,
    /** The server's order in this conversation. Monotonic per conversation, and the only sort key. */
    val sequence: Long,
    /** Empty for a deleted message: a tombstone keeps its place in the order and loses its words. */
    val body: String,
    /** The server's clock, not the sender's. What every device renders and orders by. */
    @Serializable(InstantIso::class) val createdAt: Instant,
    /** The sender's own clock, kept for the record and never used to sort. */
    @Serializable(InstantIso::class) val clientCreatedAt: Instant? = null,
    val revision: Int = 0,
    @Serializable(InstantIso::class) val editedAt: Instant? = null,
    @Serializable(InstantIso::class) val deletedAt: Instant? = null,
    val reactions: List<ReactionDto> = emptyList(),
    /**
     * True once at least one other device has acknowledged receiving it. Only ever set from a real
     * acknowledgement — never from a push that was accepted or a frame that was published.
     */
    val acknowledged: Boolean = false
)

@Serializable
data class ReactionDto(
    val accountId: String,
    val emoji: String,
    @Serializable(InstantIso::class) val createdAt: Instant
)

// ---- writes ----------------------------------------------------------------------------------

/**
 * Send one message. Idempotent on `(conversation, clientMessageId)`: a retry returns the message
 * that already exists, with the sequence it already had.
 */
@Serializable
data class SendMessageRequest(
    val clientMessageId: String,
    /** The identity of this *attempt*, for the idempotency store. A retry reuses it. */
    val operationId: String,
    val body: String,
    @Serializable(InstantIso::class) val clientCreatedAt: Instant
)

/** [message] is canonical: the client replaces its pending copy with this, ids and order included. */
@Serializable
data class MessageResponse(
    val message: MessageDto,
    /** True when this call found the message already sent under the same client id. */
    val duplicate: Boolean = false,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * Edit one's own message. [ifRevision] is the revision the editor last saw; a mismatch is refused
 * with [MessagingReasons.STALE_EDIT] rather than overwriting whatever somebody else's device did.
 */
@Serializable
data class EditMessageRequest(
    val operationId: String,
    val body: String,
    val ifRevision: Int
)

/** Add or withdraw one reaction. A null [emoji] withdraws whatever this person had. */
@Serializable
data class ReactRequest(
    val operationId: String,
    val emoji: String? = null
)

/**
 * "I have read up to this message." Idempotent and monotonic: an older position is accepted and
 * ignored rather than refused, because a slow device replaying a queue is not an error.
 */
@Serializable
data class MarkReadRequest(
    val operationId: String,
    val upToMessageId: String,
    /**
     * Whether the other members may be told. False keeps the position private to the reader's own
     * devices, which is the default the app ships with.
     */
    val share: Boolean = false
)

/**
 * "These messages reached this device." The only thing that may ever set *Delivered*.
 *
 * Bounded, authenticated and conversation-scoped. Acknowledging a message the caller cannot see
 * is refused; acknowledging one twice changes nothing.
 */
@Serializable
data class AcknowledgeRequest(val messageIds: List<String>)

// ---- reads -----------------------------------------------------------------------------------

@Serializable
data class ConversationsResponse(
    val conversations: List<ConversationDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * A bounded window of history, newest first, with a cursor for the page before it.
 *
 * Cursor-based rather than numbered, because chat history is mutable: a numbered page 3 shifts
 * every time somebody sends a message, so a scrolling reader would see rows twice or not at all.
 */
@Serializable
data class MessagesPage(
    val conversationId: String,
    val messages: List<MessageDto> = emptyList(),
    /** Pass as `before` to fetch the page above this one. Null when the conversation starts here. */
    val olderCursor: String? = null,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * Everything that happened in one conversation after a cursor — the authoritative catch-up path.
 *
 * Kinds are separate lists rather than one list of nullable-everything rows, each entry carrying
 * the sequence it was assigned. The client interleaves by sequence, which is what its `ingest`
 * already does. Every kind of change allocates a sequence, so one cursor covers all of them and a
 * device that missed a realtime frame recovers by exactly this call.
 */
@Serializable
data class ConversationSyncPage(
    val conversationId: String,
    val messages: List<MessageDto> = emptyList(),
    val edits: List<MessageEditDto> = emptyList(),
    val deletions: List<MessageDeletionDto> = emptyList(),
    val reactions: List<ReactionChangeDto> = emptyList(),
    val reads: List<ReadPositionDto> = emptyList(),
    val acknowledgements: List<AcknowledgementDto> = emptyList(),
    val memberships: List<ConversationMemberDto> = emptyList(),
    /** Pass as `after` to continue. Null when this page reached the end. */
    val nextCursor: String? = null,
    /** True when more changes exist right now; the client may keep paging without waiting. */
    val hasMore: Boolean = false,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class MessageEditDto(
    val messageId: String,
    val sequence: Long,
    val revision: Int,
    val body: String,
    @Serializable(InstantIso::class) val editedAt: Instant
)

/** A message its sender removed for everyone. The words are gone; the tombstone is the fact. */
@Serializable
data class MessageDeletionDto(
    val messageId: String,
    val sequence: Long,
    @Serializable(InstantIso::class) val deletedAt: Instant
)

@Serializable
data class ReactionChangeDto(
    val messageId: String,
    val sequence: Long,
    val accountId: String,
    /** Null means this person withdrew theirs. */
    val emoji: String? = null,
    @Serializable(InstantIso::class) val at: Instant
)

@Serializable
data class ReadPositionDto(
    val accountId: String,
    val sequence: Long,
    val upToMessageId: String,
    @Serializable(InstantIso::class) val at: Instant
)

@Serializable
data class AcknowledgementDto(
    val messageId: String,
    val sequence: Long,
    val accountId: String,
    @Serializable(InstantIso::class) val at: Instant
)

// ---- vocabulary ------------------------------------------------------------------------------

object ConversationKinds {
    const val DIRECT = "Direct"
    const val CIRCLE = "Circle"
    val all = setOf(DIRECT, CIRCLE)
}

object ConversationLifecycles {
    const val ACTIVE = "Active"
    const val CLOSED = "Closed"
    val all = setOf(ACTIVE, CLOSED)
}

object ConversationMemberStates {
    const val ACTIVE = "Active"
    const val LEFT = "Left"
    const val REMOVED = "Removed"
    val all = setOf(ACTIVE, LEFT, REMOVED)
}

/** Why a messaging call was refused. Finer than the HTTP code, and free of internal detail. */
object MessagingReasons {
    /** Blocked in either direction (2026-11-29). Deliberately not "Blocked": the blocked person is not told. */
    const val PERSON_UNAVAILABLE = "PersonUnavailable"
    /** A moderator limited this account for a time (2026-11-29). */
    const val ACCOUNT_RESTRICTED = "AccountRestricted"
    const val CONVERSATION_NOT_FOUND = "ConversationNotFound"
    const val MESSAGE_NOT_FOUND = "MessageNotFound"
    const val NOT_A_MEMBER = "NotAConversationMember"
    const val MEMBERSHIP_ENDED = "ConversationMembershipEnded"
    const val CONVERSATION_CLOSED = "ConversationClosed"
    const val NOT_THE_SENDER = "NotTheSender"

    /** Somebody edited it since this device last read it; the edit is refused, not merged. */
    const val STALE_EDIT = "StaleEdit"
    const val ALREADY_DELETED = "MessageAlreadyDeleted"
    const val UNSUPPORTED_REACTION = "UnsupportedReaction"
    const val MALFORMED = "Malformed"
}

object MessagingLimits {
    /** Matches the domain's own hard maximum; the policy's 2000 is a product choice above it. */
    const val MAX_BODY_LENGTH = 10_000

    /** One page of history. Bounded so a conversation can never be asked for whole. */
    const val MAX_HISTORY_PAGE = 100
    const val DEFAULT_HISTORY_PAGE = 50

    /** One page of catch-up, counted across every kind of change in it. */
    const val MAX_SYNC_PAGE = 200
    const val DEFAULT_SYNC_PAGE = 100

    /** Messages one call may acknowledge. A device catching up acknowledges in batches. */
    const val MAX_ACKNOWLEDGE = 200

    /** Conversations one account may hold. Bounds the list read and the fan-out. */
    const val MAX_CONVERSATIONS_PER_ACCOUNT = 500

    /**
     * How long the change log keeps a row.
     *
     * Bookkeeping for catching up, not conversation: a device offline longer than this reads history
     * instead, which is slower and complete. Messages themselves are **not** dropped for age — a
     * conversation is the history a family expects to keep, and a chat that deleted itself after a
     * week would be broken rather than private (docs/adr/0045).
     */
    const val CHANGE_LOG_DAYS = 30L

    /** How long a conversation nobody is in any more survives before it is dropped with its contents. */
    const val CLOSED_CONVERSATION_DAYS = 30L
}

/** What a realtime frame or a push wake-up says changed. Identifiers only — never a body. */
object MessagingChangeKinds {
    const val MESSAGE = "message"
    const val EDIT = "edit"
    const val DELETION = "deletion"
    const val REACTION = "reaction"
    const val READ = "read"
    const val ACKNOWLEDGEMENT = "ack"
    const val MEMBERSHIP = "membership"
    val all = setOf(MESSAGE, EDIT, DELETION, REACTION, READ, ACKNOWLEDGEMENT, MEMBERSHIP)
}

/**
 * One conversation, and the server's clock at the moment it was read.
 *
 * Lives here rather than in the backend because it is the answer to two public endpoints —
 * `POST /v1/circles/{circleId}/conversation` and `POST /v1/conversations/direct/{accountId}` — and a
 * client that cannot decode the answer cannot use them. It was backend-only until the Phase 17
 * offline gate found that the Android app had never called either.
 */
@Serializable
data class ConversationResponseBody(
    val conversation: ConversationDto,
    @Serializable(InstantIso::class) val serverTime: Instant
)
