package com.cirava.app.domain.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * How far this person has read, as a *local sequence* cursor. Monotonic: a later read
 * never moves it back. Never shown to anyone else; a read receipt is a separate,
 * opt-in operation (docs/adr/0030).
 */
data class ConversationReadState(
    val conversationId: ConversationId,
    val lastReadSequence: Long,
    val updatedAt: Instant
) {
    init {
        require(lastReadSequence >= 0)
    }
}

/** How this person arranges a conversation on this phone. Presentation only: no permission, no delivery, no priority. */
data class ConversationOrganization(
    val conversationId: ConversationId,
    val pinned: Boolean = false,
    /** Lower first among pinned conversations; assigned when pinned. */
    val pinOrder: Int = 0,
    val muted: Boolean = false,
    val archived: Boolean = false
)

/**
 * "How I see this person on my phone": a local label the owner chose, never a name
 * the other person set or the platform knows. Owner-scoped, wiped with the rest.
 */
data class PersonLabel(
    val accountId: AccountId,
    val label: String,
    val updatedAt: Instant
) {
    init {
        require(label.isNotBlank() && label.length <= MAX_LENGTH && label == label.trim())
    }

    companion object {
        const val MAX_LENGTH = 40
    }
}

/**
 * Privacy choices that leave this phone only when a backend exists. Both default to
 * the quiet option (docs/adr/0030).
 */
data class MessagingPreferences(
    /** Queue a read receipt when a conversation is read. Off: nobody is ever told. */
    val shareReadReceipts: Boolean = false
) {
    companion object {
        val Default = MessagingPreferences()
    }
}

/**
 * Bounded local cache, applied on load and on every write (docs/adr/0029). INITIAL
 * DEFAULTS — SUBJECT TO DEVICE/UX VALIDATION. The backend, when one exists, keeps the
 * history; this is a window, never the archive.
 */
data class MessagingRetentionPolicy(
    val maxMessagesPerConversation: Int = 200,
    val maxMessagesTotal: Int = 2000,
    val maxDrafts: Int = 50,
    /** Messages kept for a conversation whose membership is terminal. Zero: purged. */
    val terminalRetainMessages: Int = 0,
    val maxLabels: Int = 500
) {
    init {
        require(maxMessagesPerConversation >= 1 && maxMessagesTotal >= maxMessagesPerConversation && maxDrafts >= 0 && terminalRetainMessages >= 0 && maxLabels >= 0)
    }

    /** Newest [max] by local sequence, in sequence order. */
    fun trim(messages: List<Message>, max: Int): List<Message> =
        messages.sortedBy { it.localSequence }.takeLast(max)

    companion object {
        val InitialDefaults = MessagingRetentionPolicy()
    }
}

/** Where the last successful pull left off. Opaque to the client; the backend defines it. */
@JvmInline
value class MessagingSyncCursor(val value: String)

/**
 * Everything about *conversations* this owner keeps: metadata, membership, read and
 * organisation state, drafts, labels, preferences and the two lookup indexes. Messages
 * live in per-conversation records (docs/adr/0029).
 */
data class MessagingIndex(
    val owner: AccountId,
    val conversations: List<Conversation> = emptyList(),
    val memberships: List<ConversationMembership> = emptyList(),
    val readStates: List<ConversationReadState> = emptyList(),
    val organization: List<ConversationOrganization> = emptyList(),
    val drafts: List<Draft> = emptyList(),
    val labels: List<PersonLabel> = emptyList(),
    val preferences: MessagingPreferences = MessagingPreferences.Default,
    val cursor: MessagingSyncCursor? = null,
    val directIndex: Map<DirectPairKey, ConversationId> = emptyMap(),
    val circleIndex: Map<CircleId, ConversationId> = emptyMap()
) {
    init {
        require(conversations.map { it.id }.toSet().size == conversations.size) { "duplicate conversation" }
        require(memberships.map { it.conversationId to it.accountId }.toSet().size == memberships.size) { "duplicate membership" }
        require(readStates.map { it.conversationId }.toSet().size == readStates.size)
        require(organization.map { it.conversationId }.toSet().size == organization.size)
        require(drafts.map { it.conversationId }.toSet().size == drafts.size)
        require(labels.map { it.accountId }.toSet().size == labels.size)
    }

    fun conversation(id: ConversationId): Conversation? = conversations.firstOrNull { it.id == id }
    fun membership(id: ConversationId, account: AccountId): ConversationMembership? =
        memberships.firstOrNull { it.conversationId == id && it.accountId == account }
    fun membershipsOf(id: ConversationId): List<ConversationMembership> = memberships.filter { it.conversationId == id }
    fun readState(id: ConversationId): ConversationReadState? = readStates.firstOrNull { it.conversationId == id }
    fun organization(id: ConversationId): ConversationOrganization = organization.firstOrNull { it.conversationId == id } ?: ConversationOrganization(id)
    fun draft(id: ConversationId): Draft? = drafts.firstOrNull { it.conversationId == id }
    fun label(account: AccountId): PersonLabel? = labels.firstOrNull { it.accountId == account }

    fun withConversation(c: Conversation): MessagingIndex = copy(conversations = conversations.filterNot { it.id == c.id } + c)
    fun withMembership(m: ConversationMembership): MessagingIndex =
        copy(memberships = memberships.filterNot { it.conversationId == m.conversationId && it.accountId == m.accountId } + m)
    fun withReadState(r: ConversationReadState): MessagingIndex = copy(readStates = readStates.filterNot { it.conversationId == r.conversationId } + r)
    fun withOrganization(o: ConversationOrganization): MessagingIndex = copy(organization = organization.filterNot { it.conversationId == o.conversationId } + o)
    fun withDraft(d: Draft?, id: ConversationId): MessagingIndex = copy(drafts = drafts.filterNot { it.conversationId == id } + listOfNotNull(d))
    fun withLabel(l: PersonLabel?, account: AccountId): MessagingIndex = copy(labels = labels.filterNot { it.accountId == account } + listOfNotNull(l))
}

/**
 * One attempt to change the shared conversation that has not been acknowledged by a
 * backend. Send operations are represented by the message's own delivery state; these
 * are the follow-ups (docs/adr/0030).
 */
sealed interface PendingOperation {
    val operationId: OperationId
    val messageId: MessageId
    val createdAt: Instant
    val delivery: DeliveryState
    val retryCount: Int

    fun withDelivery(delivery: DeliveryState, retryCount: Int = this.retryCount): PendingOperation

    data class Edit(
        override val operationId: OperationId, override val messageId: MessageId, override val createdAt: Instant,
        val revision: Int, val body: String,
        override val delivery: DeliveryState = DeliveryState.AwaitingRemote, override val retryCount: Int = 0
    ) : PendingOperation {
        override fun withDelivery(delivery: DeliveryState, retryCount: Int) = copy(delivery = delivery, retryCount = retryCount)
    }

    data class DeleteForEveryone(
        override val operationId: OperationId, override val messageId: MessageId, override val createdAt: Instant,
        override val delivery: DeliveryState = DeliveryState.AwaitingRemote, override val retryCount: Int = 0
    ) : PendingOperation {
        override fun withDelivery(delivery: DeliveryState, retryCount: Int) = copy(delivery = delivery, retryCount = retryCount)
    }

    data class React(
        override val operationId: OperationId, override val messageId: MessageId, override val createdAt: Instant,
        /** Null withdraws the reaction. */
        val emoji: String?,
        override val delivery: DeliveryState = DeliveryState.AwaitingRemote, override val retryCount: Int = 0
    ) : PendingOperation {
        override fun withDelivery(delivery: DeliveryState, retryCount: Int) = copy(delivery = delivery, retryCount = retryCount)
    }

    data class ReadReceipt(
        override val operationId: OperationId, override val messageId: MessageId, override val createdAt: Instant,
        override val delivery: DeliveryState = DeliveryState.AwaitingRemote, override val retryCount: Int = 0
    ) : PendingOperation {
        override fun withDelivery(delivery: DeliveryState, retryCount: Int) = copy(delivery = delivery, retryCount = retryCount)
    }
}

/** A read receipt another person's phone sent through the backend. Only ever ingested, never inferred. */
data class RemoteReadReceipt(val accountId: AccountId, val upToSequence: Long, val at: Instant)

/**
 * The per-conversation record: the bounded message window, this owner's hidden set
 * (delete-for-me), the outbox of unacknowledged follow-ups, and the sequence counter.
 */
data class ConversationRecord(
    val conversationId: ConversationId,
    val messages: List<Message> = emptyList(),
    /** Messages this owner no longer displays. A presentation fact about *this* account; nobody else's phone changes. */
    val hidden: Set<MessageId> = emptySet(),
    val outbox: List<PendingOperation> = emptyList(),
    val nextLocalSequence: Long = 0,
    val receipts: List<RemoteReadReceipt> = emptyList()
) {
    init {
        require(messages.map { it.id }.toSet().size == messages.size) { "duplicate message" }
        require(messages.all { it.conversationId == conversationId }) { "message in the wrong record" }
        require(messages.all { it.localSequence < nextLocalSequence }) { "sequence counter behind its messages" }
        require(outbox.map { it.operationId }.toSet().size == outbox.size) { "duplicate operation" }
        require(receipts.map { it.accountId }.toSet().size == receipts.size)
    }

    fun message(id: MessageId): Message? = messages.firstOrNull { it.id == id }

    /** Appends with the next sequence. */
    fun append(build: (sequence: Long) -> Message): ConversationRecord {
        val m = build(nextLocalSequence)
        return copy(messages = messages + m, nextLocalSequence = nextLocalSequence + 1)
    }

    fun replace(m: Message): ConversationRecord = copy(messages = messages.map { if (it.id == m.id) m else it })

    companion object {
        fun empty(id: ConversationId) = ConversationRecord(id)
    }
}

sealed interface MessagingStoreStatus {
    data object Loading : MessagingStoreStatus
    data object Ready : MessagingStoreStatus
    data object Corrupt : MessagingStoreStatus
    data object KeyUnavailable : MessagingStoreStatus

    /** No signed-in owner: nothing is loaded and nothing can be read. */
    data object NoOwner : MessagingStoreStatus
}
