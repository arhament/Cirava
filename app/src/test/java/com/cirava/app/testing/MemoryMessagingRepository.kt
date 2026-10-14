package com.cirava.app.testing

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationHandle
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationRecord
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.MessagingIndex
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingRetentionPolicy
import com.cirava.app.domain.messaging.MessagingStorageException
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.MessagingSyncCursor
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.SendOperation
import com.cirava.app.domain.messaging.SyncAck
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import java.time.Instant

/**
 * The messaging repository contract in memory, with the same owner and retention
 * semantics as the Keystore one, for JVM tests of everything above it. Keeps the
 * "files" as maps so a test can inspect what would be on disk.
 */
class MemoryMessagingRepository(private val retention: MessagingRetentionPolicy = MessagingRetentionPolicy.InitialDefaults) : MessagingRepository {
    /** What survives unbind: the encrypted files, by owner. */
    private var storedIndex: MessagingIndex? = null
    private var storedRecords: Map<ConversationId, ConversationRecord> = emptyMap()

    private val mutableStatus = MutableStateFlow<MessagingStoreStatus>(MessagingStoreStatus.NoOwner)
    override val status: StateFlow<MessagingStoreStatus> = mutableStatus.asStateFlow()
    private val mutableOwner = MutableStateFlow<AccountId?>(null)
    override val owner: StateFlow<AccountId?> = mutableOwner.asStateFlow()
    private val indexState = MutableStateFlow<MessagingIndex?>(null)
    override val index: Flow<MessagingIndex> = indexState.filterNotNull()
    private val records = MutableStateFlow<Map<ConversationId, ConversationRecord>>(emptyMap())
    private val mutableRevision = MutableStateFlow(0L)
    override val revision: StateFlow<Long> = mutableRevision.asStateFlow()

    val appended = mutableListOf<MessagingEvent>()
    private val eventFlow = MutableSharedFlow<MessagingEvent>(extraBufferCapacity = 64)
    override val events: Flow<MessagingEvent> = eventFlow.asSharedFlow()

    var failNextWrites = 0
    var indexWrites = 0
    var conversationWrites = 0
    var wipes = 0
    /** Simulates a store that cannot be trusted on the next bind. */
    var bindFailsWith: MessagingStoreStatus? = null

    override suspend fun bind(account: AccountId) {
        if (mutableOwner.value == account && mutableStatus.value != MessagingStoreStatus.NoOwner) return
        mutableOwner.value = account
        bindFailsWith?.let { mutableStatus.value = it; return }
        val stored = storedIndex
        val base = if (stored == null || stored.owner != account) {
            if (stored != null) { storedIndex = null; storedRecords = emptyMap(); wipes += 1 }
            MessagingIndex(account)
        } else stored
        indexState.value = base
        records.value = storedRecords.filterKeys { id -> base.conversations.any { it.id == id } }
        mutableStatus.value = MessagingStoreStatus.Ready
        mutableRevision.value += 1
    }

    override suspend fun unbind() { drop() }

    override suspend fun wipe() {
        storedIndex = null; storedRecords = emptyMap(); wipes += 1
        drop()
    }

    override suspend fun reset() {
        val account = mutableOwner.value ?: return
        storedIndex = MessagingIndex(account); storedRecords = emptyMap()
        indexState.value = storedIndex; records.value = emptyMap()
        mutableStatus.value = MessagingStoreStatus.Ready
        mutableRevision.value += 1
    }

    private fun drop() {
        mutableOwner.value = null; indexState.value = null; records.value = emptyMap()
        mutableStatus.value = MessagingStoreStatus.NoOwner
        mutableRevision.value += 1
    }

    override suspend fun getIndex(): MessagingIndex = indexState.value ?: throw MessagingStorageException()

    override suspend fun updateIndex(transform: (MessagingIndex) -> MessagingIndex) {
        val current = ready()
        failing()
        val next = transform(current)
        val (retainedIndex, retainedRecords) = retained(next, records.value)
        storedIndex = retainedIndex; storedRecords = retainedRecords
        indexState.value = retainedIndex; records.value = retainedRecords
        indexWrites += 1
        mutableRevision.value += 1
    }

    override fun observeConversation(id: ConversationId): Flow<ConversationRecord?> = records.map { it[id] }.distinctUntilChanged()
    override suspend fun getConversation(id: ConversationId): ConversationRecord? = records.value[id]

    override suspend fun updateConversation(id: ConversationId, transform: (ConversationRecord) -> ConversationRecord) {
        val index = ready()
        failing()
        val next = transform(records.value[id] ?: ConversationRecord.empty(id))
        require(next.conversationId == id)
        val (_, retainedRecords) = retained(index, records.value + (id to next))
        records.value = retainedRecords
        storedRecords = records.value
        conversationWrites += 1
        mutableRevision.value += 1
    }

    override suspend fun updateConversationAndIndex(id: ConversationId, conversation: (ConversationRecord) -> ConversationRecord, index: (MessagingIndex) -> MessagingIndex) {
        val current = ready()
        failing()
        val nextIndex = index(current)
        val nextRecord = conversation(records.value[id] ?: ConversationRecord.empty(id))
        val (retainedIndex, retainedRecords) = retained(nextIndex, records.value + (id to nextRecord))
        storedIndex = retainedIndex; storedRecords = retainedRecords
        indexState.value = retainedIndex; records.value = retainedRecords
        conversationWrites += 1; indexWrites += 1
        mutableRevision.value += 1
    }

    override suspend fun deleteConversation(id: ConversationId) {
        ready()
        records.value = records.value - id
        storedRecords = records.value
        mutableRevision.value += 1
    }

    override suspend fun appendEvent(event: MessagingEvent) {
        appended += event
        eventFlow.emit(event)
    }

    private fun ready(): MessagingIndex {
        if (mutableStatus.value != MessagingStoreStatus.Ready) throw MessagingStorageException()
        return indexState.value ?: throw MessagingStorageException()
    }

    private fun failing() {
        if (failNextWrites > 0) { failNextWrites -= 1; throw MessagingStorageException() }
    }

    private fun retained(index: MessagingIndex, recordsIn: Map<ConversationId, ConversationRecord>): Pair<MessagingIndex, Map<ConversationId, ConversationRecord>> {
        val known = index.conversations.map { it.id }.toSet()
        var out = recordsIn.filterKeys { it in known }.mapValues { (id, r) -> trim(index, id, r) }
        val total = out.values.sumOf { it.messages.size }
        if (total > retention.maxMessagesTotal) {
            val excess = total - retention.maxMessagesTotal
            val ordered = out.values.flatMap { r -> r.messages.map { r.conversationId to it } }.sortedWith(compareBy({ it.second.createdAt }, { it.second.localSequence }))
            val drop = ordered.take(excess).groupBy({ it.first }, { it.second.id })
            out = out.mapValues { (id, r) -> drop[id]?.let { ids -> r.copy(messages = r.messages.filterNot { it.id in ids.toSet() }) } ?: r }
        }
        return index.copy(
            drafts = index.drafts.sortedByDescending { it.updatedAt }.take(retention.maxDrafts).filter { it.conversationId in known },
            labels = index.labels.sortedByDescending { it.updatedAt }.take(retention.maxLabels)
        ) to out
    }

    private fun trim(index: MessagingIndex, id: ConversationId, record: ConversationRecord): ConversationRecord {
        val terminal = index.membership(id, index.owner)?.state?.isTerminal ?: true
        val max = if (terminal) retention.terminalRetainMessages else retention.maxMessagesPerConversation
        val kept = retention.trim(record.messages, max)
        val keptIds = kept.map { it.id }.toSet()
        return record.copy(messages = kept, hidden = record.hidden.filter { it in keptIds }.toSet(), outbox = if (terminal) emptyList() else record.outbox.filter { it.messageId in keptIds })
    }

    /** What is on "disk" for inspection: null when wiped. */
    fun storedIndexOrNull(): MessagingIndex? = storedIndex
    fun storedRecord(id: ConversationId): ConversationRecord? = storedRecords[id]
}

/**
 * A deterministic stand-in for a backend, for contract tests only. It scripts answers;
 * it never pretends to be a server and is never bound in the app.
 */
class FakeMessagingSyncGateway : MessagingSyncGateway {
    sealed interface Script {
        data object Accept : Script
        data object Unavailable : Script
        data object Unauthorized : Script
        data class Reject(val reason: com.cirava.app.domain.messaging.FailureReason) : Script
    }

    var script: Script = Script.Accept
    var serverClock: Instant = Instant.parse("2026-09-17T12:00:00Z")
    private var sequence = 100L
    val sent = mutableListOf<SendOperation>()
    val acknowledged = mutableSetOf<MessageId>()
    private val applied = mutableMapOf<String, SyncAck.Accepted>()
    var pending: List<RemoteBatch> = emptyList()

    override suspend fun send(operation: SendOperation): SyncAck {
        sent += operation
        applied[operation.operationId.value]?.let { return SyncAck.Duplicate(it.serverSequence, it.serverCreatedAt) }
        return when (val s = script) {
            Script.Accept -> SyncAck.Accepted("srv-${operation.operationId.value}", sequence++, serverClock).also { applied[operation.operationId.value] = it }
            Script.Unavailable -> SyncAck.Unavailable
            Script.Unauthorized -> SyncAck.Unauthorized
            is Script.Reject -> SyncAck.Rejected(s.reason)
        }
    }

    override suspend fun pull(cursor: MessagingSyncCursor?): RemoteBatch {
        val next = pending.firstOrNull() ?: return RemoteBatch(emptyList(), cursor)
        pending = pending.drop(1)
        return next
    }

    override suspend fun acknowledge(messageIds: Set<MessageId>) { acknowledged += messageIds }

    // ---- conversations the server names -----------------------------------------------------------

    /** Every conversation this fake has been asked to open, so a test can assert it was asked at all. */
    val opened = mutableListOf<String>()

    /**
     * The ids this fake hands out, which are deliberately **not** the ones the caller would invent.
     *
     * A fake that echoed back whatever id it was given would let `MessagingService` keep minting its
     * own and every test would still pass — which is exactly how the missing call went unnoticed. A
     * distinguishable prefix means a conversation addressed with a locally-minted id is visible in an
     * assertion.
     */
    private var conversations = 0
    fun nextServerId(): ConversationId = ConversationId("srv-conv-${++conversations}")

    override suspend fun openCircleConversation(circleId: CircleId): ConversationHandle {
        opened += "circle:${circleId.value}"
        return handle()
    }

    override suspend fun openDirectConversation(other: AccountId): ConversationHandle {
        opened += "direct:${other.value}"
        return handle()
    }

    private fun handle(): ConversationHandle = when (script) {
        Script.Accept -> ConversationHandle.Open(nextServerId(), serverClock, lastSequence = 0)
        Script.Unavailable -> ConversationHandle.Offline
        Script.Unauthorized -> ConversationHandle.Refused(com.cirava.app.domain.messaging.MessagingError.NotSignedIn)
        is Script.Reject -> ConversationHandle.Refused(com.cirava.app.domain.messaging.MessagingError.ConversationNotFound)
    }
}
