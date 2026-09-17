package com.cirava.app.data.driving

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingRecord
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingRetentionPolicy
import com.cirava.app.domain.driving.DrivingStorageException
import com.cirava.app.domain.driving.DrivingStoreStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The driving record on the Android Keystore, in the shape of the safety and place
 * stores: one encrypted, atomically written record, read once, held in memory, every
 * write persisted in full before the in-memory copy changes, retention on load and
 * write, fail-closed on corruption (docs/adr/0025).
 */
@Singleton
class KeystoreDrivingRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val clock: Clock,
    private val retention: DrivingRetentionPolicy
) : DrivingRepository {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val mutex = Mutex()
    private val file = KeystoreRecordFile(
        context = context,
        directoryName = DIRECTORY,
        fileName = FILE_NAME,
        keyAlias = KEY_ALIAS,
        associatedDataLabel = ASSOCIATED_DATA
    )

    private val mutableStatus = MutableStateFlow<DrivingStoreStatus>(DrivingStoreStatus.Loading)
    override val status: StateFlow<DrivingStoreStatus> = mutableStatus.asStateFlow()

    private val stored = MutableStateFlow(DrivingRecord.Empty)
    override val record: Flow<DrivingRecord> = stored.onStart { ensureLoaded() }
    private var loaded = false

    private val eventFlow = MutableSharedFlow<DrivingEvent>(extraBufferCapacity = 64)
    override val events: Flow<DrivingEvent> = eventFlow.asSharedFlow()

    override suspend fun get(): DrivingRecord {
        ensureLoaded()
        return stored.value
    }

    override suspend fun update(transform: (DrivingRecord) -> DrivingRecord) {
        ensureLoaded()
        mutex.withLock {
            if (mutableStatus.value != DrivingStoreStatus.Ready) throw DrivingStorageException()
            val next = retained(transform(stored.value))
            try {
                withContext(ioDispatcher) { file.write(StoredDrivingCodec.encode(next)) }
            } catch (e: Exception) {
                throw DrivingStorageException(e)
            }
            stored.value = next
        }
    }

    override suspend fun appendEvent(event: DrivingEvent) {
        eventFlow.emit(event)
    }

    override suspend fun reset() = mutex.withLock {
        withContext(ioDispatcher) { file.clear() }
        stored.value = DrivingRecord.Empty
        loaded = true
        mutableStatus.value = DrivingStoreStatus.Ready
    }

    private suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        val outcome = withContext(ioDispatcher) {
            runCatching { file.read()?.let(StoredDrivingCodec::decode) ?: DrivingRecord.Empty }
        }
        outcome.fold(
            onSuccess = { loadedRecord ->
                stored.value = retained(loadedRecord)
                mutableStatus.value = DrivingStoreStatus.Ready
            },
            onFailure = { e ->
                mutableStatus.value = when (e) {
                    is RecordFileException.KeyUnavailable -> DrivingStoreStatus.KeyUnavailable
                    else -> DrivingStoreStatus.Corrupt
                }
            }
        )
        loaded = true
    }

    private fun retained(r: DrivingRecord): DrivingRecord = r.copy(sessions = retention.apply(r.sessions, clock.instant()))

    private companion object {
        const val KEY_ALIAS = "cirava.driving.v1"
        const val DIRECTORY = "driving"
        const val FILE_NAME = "driving.bin"
        const val ASSOCIATED_DATA = "cirava.driving.v1"
    }
}
