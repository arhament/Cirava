package com.cirava.app.data.messaging

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationRecord
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.MessagingIndex
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.MessagingStorageException
import com.cirava.app.domain.messaging.MessagingStoreStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One owner's conversations on the Android Keystore: an index record and one record per
 * conversation, all under one alias, each bound to its own associated-data label so a
 * conversation file cannot be presented as another or as the index (docs/adr/0029).
 *
 * Consistency: **the index is the authority for which conversations exist.** On bind,
 * a conversation file the index does not name is deleted; an index entry with a
 * missing or unreadable file becomes a conversation with no cached messages (the
 * unreadable file is deleted, [recoveries] counts it); an unreadable index is fatal
 * (Corrupt/KeyUnavailable, explicit reset only). A send writes the conversation file,
 * then — only when the index changes — the index; nothing observable depends on the
 * two landing together. Retention is applied on load and on every write. Nothing is
 * read or written for an owner other than the bound one.
 */
@Singleton
class KeystoreMessagingRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val retention: MessagingRetentionPolicy
) : MessagingRepository {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val mutex = Mutex()

    private val mutableStatus = MutableStateFlow<MessagingStoreStatus>(MessagingStoreStatus.NoOwner)
    override val status: StateFlow<MessagingStoreStatus> = mutableStatus.asStateFlow()

    private val mutableOwner = MutableStateFlow<AccountId?>(null)
    override val owner: StateFlow<AccountId?> = mutableOwner.asStateFlow()

    private val indexState = MutableStateFlow<MessagingIndex?>(null)
    override val index: Flow<MessagingIndex> = indexState.filterNotNull()

    private val records = MutableStateFlow<Map<ConversationId, ConversationRecord>>(emptyMap())

    private val mutableRevision = MutableStateFlow(0L)
    override val revision: StateFlow<Long> = mutableRevision.asStateFlow()

    private val mutableRecoveries = MutableStateFlow(0)
    /** Conversation files dropped because they could not be read or were not in the index. For tests and diagnostics. */
    val recoveries: StateFlow<Int> = mutableRecoveries.asStateFlow()

    private val eventFlow = MutableSharedFlow<MessagingEvent>(extraBufferCapacity = 64)
    override val events: Flow<MessagingEvent> = eventFlow.asSharedFlow()

    private val directory: File get() = File(context.filesDir, DIRECTORY)
    private val indexFile = record(INDEX_FILE, INDEX_LABEL)

    // ---- lifecycle -----------------------------------------------------------------------------

    override suspend fun bind(account: AccountId) = mutex.withLock {
        if (mutableOwner.value == account && mutableStatus.value != MessagingStoreStatus.NoOwner) return@withLock
        mutableOwner.value = account
        mutableStatus.value = MessagingStoreStatus.Loading
        val loaded = withContext(ioDispatcher) {
            runCatching { indexFile.read()?.let(StoredMessagingCodec::decodeIndex) }
        }
        loaded.fold(
            onSuccess = { stored ->
                val base = when {
                    stored == null -> MessagingIndex(account)
                    stored.owner != account -> {
                        // Somebody else's conversations. Never shown: the store is reset before this owner uses it.
                        withContext(ioDispatcher) { wipeFiles() }
                        MessagingIndex(account)
                    }
                    else -> stored
                }
                val conversationRecords = withContext(ioDispatcher) { loadConversations(base) }
                val (retainedIndex, retainedRecords) = retained(base, conversationRecords)
                withContext(ioDispatcher) { persistDifferences(base, conversationRecords, retainedIndex, retainedRecords) }
                indexState.value = retainedIndex
                records.value = retainedRecords
                mutableStatus.value = MessagingStoreStatus.Ready
                mutableRevision.value += 1
            },
            onFailure = { e ->
                indexState.value = null
                records.value = emptyMap()
                mutableStatus.value = if (e is RecordFileException.KeyUnavailable) MessagingStoreStatus.KeyUnavailable else MessagingStoreStatus.Corrupt
            }
        )
    }

    override suspend fun unbind() = mutex.withLock { dropMemory() }

    override suspend fun wipe() = mutex.withLock {
        withContext(ioDispatcher) {
            wipeFiles()
            indexFile.clear() // also drops the key: nothing recovered from the directory can ever be read again
        }
        dropMemory()
    }

    override suspend fun reset() = mutex.withLock {
        val account = mutableOwner.value ?: return@withLock
        withContext(ioDispatcher) { wipeFiles(); indexFile.clear() }
        indexState.value = MessagingIndex(account)
        records.value = emptyMap()
        mutableStatus.value = MessagingStoreStatus.Ready
        mutableRevision.value += 1
    }

    private fun dropMemory() {
        mutableOwner.value = null
        indexState.value = null
        records.value = emptyMap()
        mutableStatus.value = MessagingStoreStatus.NoOwner
        mutableRevision.value += 1
    }

    // ---- reads ---------------------------------------------------------------------------------

    override suspend fun getIndex(): MessagingIndex = indexState.value ?: throw MessagingStorageException()

    override fun observeConversation(id: ConversationId): Flow<ConversationRecord?> = records.map { it[id] }.distinctUntilChanged()

    override suspend fun getConversation(id: ConversationId): ConversationRecord? = records.value[id]

    // ---- writes --------------------------------------------------------------------------------

    override suspend fun updateIndex(transform: (MessagingIndex) -> MessagingIndex) = mutex.withLock {
        val current = ready()
        val (nextIndex, nextRecords) = retained(transform(current), records.value)
        writeIndexLocked(nextIndex)
        persistRecordDifferencesLocked(records.value, nextRecords)
        indexState.value = nextIndex
        records.value = nextRecords
        mutableRevision.value += 1
    }

    override suspend fun updateConversation(id: ConversationId, transform: (ConversationRecord) -> ConversationRecord) = mutex.withLock {
        val index = ready()
        val next = transform(records.value[id] ?: ConversationRecord.empty(id))
        require(next.conversationId == id)
        // Retention over the whole store: this record first, then any other the total bound reaches.
        val (_, retainedRecords) = retained(index, records.value + (id to next))
        retainedRecords[id]?.let { writeConversationLocked(it) }
        persistRecordDifferencesLocked(records.value + (id to (retainedRecords[id] ?: next)), retainedRecords)
        records.value = retainedRecords
        mutableRevision.value += 1
    }

    override suspend fun updateConversationAndIndex(
        id: ConversationId,
        conversation: (ConversationRecord) -> ConversationRecord,
        index: (MessagingIndex) -> MessagingIndex
    ) = mutex.withLock {
        val current = ready()
        val nextIndex = index(current)
        val nextRecord = conversation(records.value[id] ?: ConversationRecord.empty(id))
        require(nextRecord.conversationId == id)
        val (retainedIndex, retainedRecords) = retained(nextIndex, records.value + (id to nextRecord))
        // Conversation first: the messages are durable before the index names anything new about them.
        retainedRecords[id]?.let { writeConversationLocked(it) }
        writeIndexLocked(retainedIndex)
        persistRecordDifferencesLocked(records.value + (id to nextRecord), retainedRecords)
        indexState.value = retainedIndex
        records.value = retainedRecords
        mutableRevision.value += 1
    }

    override suspend fun deleteConversation(id: ConversationId) = mutex.withLock {
        ready()
        withContext(ioDispatcher) { conversationFile(id).deleteFile() }
        records.value = records.value - id
        mutableRevision.value += 1
    }

    override suspend fun appendEvent(event: MessagingEvent) {
        eventFlow.emit(event)
    }

    // ---- internals -----------------------------------------------------------------------------

    private fun ready(): MessagingIndex {
        if (mutableStatus.value != MessagingStoreStatus.Ready) throw MessagingStorageException()
        return indexState.value ?: throw MessagingStorageException()
    }

    private suspend fun writeIndexLocked(index: MessagingIndex) {
        try {
            withContext(ioDispatcher) { indexFile.write(StoredMessagingCodec.encodeIndex(index)) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw MessagingStorageException(e)
        }
    }

    private suspend fun writeConversationLocked(record: ConversationRecord) {
        try {
            withContext(ioDispatcher) { conversationFile(record.conversationId).write(StoredMessagingCodec.encodeConversation(record)) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw MessagingStorageException(e)
        }
    }

    /** Writes every record that changed and deletes every record that vanished. */
    private suspend fun persistRecordDifferencesLocked(before: Map<ConversationId, ConversationRecord>, after: Map<ConversationId, ConversationRecord>) {
        after.forEach { (id, record) -> if (before[id] != record) writeConversationLocked(record) }
        (before.keys - after.keys).forEach { id -> withContext(ioDispatcher) { conversationFile(id).deleteFile() } }
    }

    private suspend fun persistDifferences(
        loadedIndex: MessagingIndex, loadedRecords: Map<ConversationId, ConversationRecord>,
        retainedIndex: MessagingIndex, retainedRecords: Map<ConversationId, ConversationRecord>
    ) {
        // Best effort on load: a write that fails here surfaces on the next write, not as a failed bind.
        runCatching {
            if (retainedIndex != loadedIndex) indexFile.write(StoredMessagingCodec.encodeIndex(retainedIndex))
            retainedRecords.forEach { (id, record) -> if (loadedRecords[id] != record) conversationFile(id).write(StoredMessagingCodec.encodeConversation(record)) }
            (loadedRecords.keys - retainedRecords.keys).forEach { conversationFile(it).deleteFile() }
        }
    }

    /**
     * Every conversation the index names, from its file; files the index does not name
     * are orphans and go; an unreadable file is dropped and counted (the index keeps the
     * conversation, now with no cached messages).
     */
    private fun loadConversations(index: MessagingIndex): Map<ConversationId, ConversationRecord> {
        val expected = index.conversations.associateBy { fileNameFor(it.id) }
        directory.listFiles()?.forEach { f ->
            if (f.name.startsWith(CONVERSATION_PREFIX) && f.name.endsWith(RECORD_SUFFIX) && f.name !in expected) {
                f.delete()
                mutableRecoveries.value += 1
            }
        }
        return index.conversations.mapNotNull { c ->
            val file = conversationFile(c.id)
            val record = runCatching { file.read()?.let(StoredMessagingCodec::decodeConversation) }.getOrElse {
                file.deleteFile()
                mutableRecoveries.value += 1
                null
            }
            record?.takeIf { it.conversationId == c.id }?.let { c.id to it }
        }.toMap()
    }

    /** Retention over the whole store: per conversation, terminal conversations, total, drafts, labels. */
    private fun retained(index: MessagingIndex, recordsIn: Map<ConversationId, ConversationRecord>): Pair<MessagingIndex, Map<ConversationId, ConversationRecord>> {
        val known = index.conversations.map { it.id }.toSet()
        var out = recordsIn.filterKeys { it in known }.mapValues { (id, r) -> trimForConversation(index, id, r) }
        val total = out.values.sumOf { it.messages.size }
        if (total > retention.maxMessagesTotal) {
            // Drop the oldest across the store by (createdAt, sequence) until inside the bound.
            val excess = total - retention.maxMessagesTotal
            val ordered = out.values.flatMap { r -> r.messages.map { r.conversationId to it } }.sortedWith(compareBy({ it.second.createdAt }, { it.second.localSequence }))
            val drop = ordered.take(excess).groupBy({ it.first }, { it.second.id })
            out = out.mapValues { (id, r) -> drop[id]?.let { ids -> r.copy(messages = r.messages.filterNot { it.id in ids.toSet() }) } ?: r }
        }
        val drafts = index.drafts.sortedByDescending { it.updatedAt }.take(retention.maxDrafts).filter { it.conversationId in known }
        val labels = index.labels.sortedByDescending { it.updatedAt }.take(retention.maxLabels)
        return index.copy(drafts = drafts, labels = labels) to out
    }

    private fun trimForConversation(index: MessagingIndex, id: ConversationId, record: ConversationRecord): ConversationRecord {
        val terminal = index.membership(id, index.owner)?.state?.isTerminal ?: true
        val max = if (terminal) retention.terminalRetainMessages else retention.maxMessagesPerConversation
        val kept: List<Message> = retention.trim(record.messages, max)
        val keptIds = kept.map { it.id }.toSet()
        return record.copy(
            messages = kept,
            hidden = record.hidden.filter { it in keptIds }.toSet(),
            outbox = if (terminal) emptyList() else record.outbox.filter { it.messageId in keptIds }
        )
    }

    private fun wipeFiles() {
        directory.listFiles()?.forEach { f ->
            if (f.name.endsWith(RECORD_SUFFIX) || f.name.endsWith(".tmp")) {
                if (!f.delete() && f.exists()) runCatching { f.writeBytes(ByteArray(0)) }
            }
        }
    }

    private fun record(fileName: String, label: String) = KeystoreRecordFile(
        context = context, directoryName = DIRECTORY, fileName = fileName, keyAlias = KEY_ALIAS, associatedDataLabel = label
    )

    private fun conversationFile(id: ConversationId) = record(fileNameFor(id), "$CONVERSATION_LABEL:${id.value}")

    /** A conversation id is opaque and may be anything a backend issues; the file name is its digest. */
    private fun fileNameFor(id: ConversationId): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.value.toByteArray(Charsets.UTF_8))
        return CONVERSATION_PREFIX + digest.joinToString("") { "%02x".format(it) } + RECORD_SUFFIX
    }

    private companion object {
        const val KEY_ALIAS = "cirava.messaging.v1"
        const val DIRECTORY = "messaging"
        const val INDEX_FILE = "index.bin"
        const val INDEX_LABEL = "cirava.messaging.index.v1"
        const val CONVERSATION_PREFIX = "c-"
        const val RECORD_SUFFIX = ".bin"
        const val CONVERSATION_LABEL = "cirava.messaging.conversation.v1"
    }
}
