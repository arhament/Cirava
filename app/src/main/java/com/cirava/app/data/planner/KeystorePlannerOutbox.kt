package com.cirava.app.data.planner

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.domain.planner.PendingOperation
import com.cirava.app.domain.planner.PlannerOutbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The planner's pending changes, encrypted on the device (docs/adr/0044).
 *
 * Encrypted because it holds the same things the planner does — who is going where, what a
 * family has to buy — and it sits on disk for exactly as long as the phone is out of
 * signal. Leaving it in the clear "because it is only a queue" would put in plaintext the
 * data the rest of the feature is careful about.
 *
 * Fail-closed, like every other Cirava record: `KeystoreRecordFile` writes atomically, and
 * a queue that will not decode is treated as **empty**. Losing a queued tick is a small
 * harm and the person can tick it again; acting on a forged or half-read one is not, and
 * they could not.
 */
@Singleton
class KeystorePlannerOutbox @Inject constructor(
    context: Context
) : PlannerOutbox {

    private val record = KeystoreRecordFile(
        context = context,
        directoryName = DIRECTORY,
        fileName = FILE_NAME,
        keyAlias = KEY_ALIAS,
        associatedDataLabel = ASSOCIATED_DATA
    )
    private val lock = Mutex()

    override suspend fun pending(): List<PendingOperation> = lock.withLock { read() }

    override suspend fun enqueue(operation: PendingOperation) = lock.withLock {
        val current = read().toMutableList()
        // Collapsed by key: answering "going" and then "can't" before the phone reconnects leaves
        // the later answer, not an argument between the two of them.
        current.removeAll { it.key == operation.key }
        current += operation
        // Oldest out first when full. An unbounded queue is its own failure, and today's shopping
        // is worth more than a three-week-old intent nobody remembers forming.
        while (current.size > PlannerOutbox.MAX_PENDING) current.removeAt(0)
        write(current.sortedBy { it.queuedAt })
    }

    override suspend fun remove(key: String) = lock.withLock {
        write(read().filterNot { it.key == key })
    }

    override suspend fun clear() = lock.withLock {
        withContext(Dispatchers.IO) { runCatching { record.clear() } }
        Unit
    }

    private suspend fun read(): List<PendingOperation> = withContext(Dispatchers.IO) {
        val bytes = runCatching { record.read() }.getOrNull() ?: return@withContext emptyList()
        runCatching { StoredOutboxCodec.decode(bytes) }.getOrElse {
            // Unreadable is empty, never something to act on. The bad record goes, so the same
            // failure is not rediscovered on every read.
            runCatching { record.clear() }
            emptyList()
        }
    }

    private suspend fun write(operations: List<PendingOperation>) = withContext(Dispatchers.IO) {
        runCatching { record.write(StoredOutboxCodec.encode(operations)) }
        Unit
    }

    private companion object {
        const val DIRECTORY = "planner"
        const val FILE_NAME = "outbox.bin"
        const val KEY_ALIAS = "cirava.planner.outbox"
        const val ASSOCIATED_DATA = "cirava.planner.outbox.v1"
    }
}
