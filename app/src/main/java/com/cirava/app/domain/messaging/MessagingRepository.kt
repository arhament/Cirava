package com.cirava.app.domain.messaging

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Storage boundary for one owner's conversations. Whatever backs it keeps the index and
 * each conversation under device-bound encryption, writes atomically, fails closed on
 * corruption, applies [MessagingRetentionPolicy], and answers only for the owner it
 * was bound to (docs/adr/0029).
 *
 * Two files per owner — an index and one record per conversation — with one rule:
 * **the index is the authority for which conversations exist.** A conversation file
 * the index does not name is an orphan and is removed on load; an index entry whose
 * file is missing or unreadable is a conversation with no cached messages, not a
 * corrupt store. Only the index itself being unreadable is fatal.
 */
interface MessagingRepository {
    val status: StateFlow<MessagingStoreStatus>

    /** The bound owner, or null. */
    val owner: StateFlow<AccountId?>

    /**
     * Loads the store for [account], resetting it first if it belongs to somebody
     * else. Idempotent for the same owner. Status becomes Ready, Corrupt or
     * KeyUnavailable.
     */
    suspend fun bind(account: AccountId)

    /** Drops the in-memory state and reports [MessagingStoreStatus.NoOwner]; the encrypted files stay for the same owner's return. */
    suspend fun unbind()

    /** Removes every file and the key, then reports [MessagingStoreStatus.NoOwner]. Sign-out and revocation (docs/adr/0029). */
    suspend fun wipe()

    /** Discards a corrupt or unreadable store so a fresh one can be started for the bound owner. Only on explicit request. */
    suspend fun reset()

    val index: Flow<MessagingIndex>
    suspend fun getIndex(): MessagingIndex

    /** Bumped after every successful write to the index or to any conversation record: what the list screens re-read on. */
    val revision: StateFlow<Long>

    /** Throws [MessagingStorageException] when the store is unavailable; nothing changes then. */
    suspend fun updateIndex(transform: (MessagingIndex) -> MessagingIndex)

    fun observeConversation(id: ConversationId): Flow<ConversationRecord?>
    suspend fun getConversation(id: ConversationId): ConversationRecord?

    /** Creates the record if absent. Throws [MessagingStorageException] with nothing changed on failure. */
    suspend fun updateConversation(id: ConversationId, transform: (ConversationRecord) -> ConversationRecord)

    /**
     * The conversation record first, then the index: if the second write fails the
     * index still names the conversation and the messages are already durable; if the
     * process dies between them the same holds. Nothing observable depends on the order
     * being the other way round.
     */
    suspend fun updateConversationAndIndex(
        id: ConversationId,
        conversation: (ConversationRecord) -> ConversationRecord,
        index: (MessagingIndex) -> MessagingIndex
    )

    /** Removes the record and its file. Purge after terminal membership (docs/adr/0027). */
    suspend fun deleteConversation(id: ConversationId)

    suspend fun appendEvent(event: MessagingEvent)
    val events: Flow<MessagingEvent>
}

class MessagingStorageException(cause: Throwable? = null) : Exception("Messaging storage is unavailable", cause)
