package com.cirava.app.data.safety

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetyRetentionPolicy
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetyStorageException
import com.cirava.app.domain.safety.SafetyStoreStatus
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Safety sessions and alerts on the Android Keystore (docs/adr/0021), in the shape of
 * `KeystorePlaceRepository`: one encrypted, atomically written record, read once,
 * held in memory, every write persisted in full before the in-memory copy changes.
 * [SafetyRetentionPolicy] is applied on load and on every write, so the file never
 * becomes a history.
 *
 * Fails closed: a record that cannot be authenticated or decoded puts the store in
 * [SafetyStoreStatus.Corrupt] (or [SafetyStoreStatus.KeyUnavailable]); reads return
 * nothing and writes throw until the person explicitly chooses [reset]. Events are
 * not persisted: they are the live audit stream for the notification pipeline.
 */
@Singleton
class KeystoreSafetyRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val clock: Clock,
    private val retention: SafetyRetentionPolicy
) : SafetyRepository {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val mutex = Mutex()
    private val record = KeystoreRecordFile(
        context = context,
        directoryName = DIRECTORY,
        fileName = FILE_NAME,
        keyAlias = KEY_ALIAS,
        associatedDataLabel = ASSOCIATED_DATA
    )

    private val mutableStatus = MutableStateFlow<SafetyStoreStatus>(SafetyStoreStatus.Loading)
    override val status: StateFlow<SafetyStoreStatus> = mutableStatus.asStateFlow()

    private val stored = MutableStateFlow(StoredSafety.Empty)
    private var loaded = false

    private val eventFlow = MutableSharedFlow<SafetyEvent>(extraBufferCapacity = 64)
    override val events: Flow<SafetyEvent> = eventFlow.asSharedFlow()

    override fun observeSessions(): Flow<List<SafetySession>> =
        stored.onStart { ensureLoaded() }.map { it.sessions }.distinctUntilChanged()

    override fun observeAlerts(): Flow<List<SafetyAlert>> =
        stored.onStart { ensureLoaded() }.map { it.alerts }.distinctUntilChanged()

    override suspend fun getSession(id: SafetySessionId): SafetySession? {
        ensureLoaded()
        return stored.value.sessions.firstOrNull { it.id == id }
    }

    override suspend fun getSessions(): List<SafetySession> {
        ensureLoaded()
        return stored.value.sessions
    }

    override suspend fun getAlert(id: SafetyAlertId): SafetyAlert? {
        ensureLoaded()
        return stored.value.alerts.firstOrNull { it.id == id }
    }

    override suspend fun getAlerts(): List<SafetyAlert> {
        ensureLoaded()
        return stored.value.alerts
    }

    override suspend fun saveSession(session: SafetySession) = mutate { s ->
        s.copy(sessions = s.sessions.filterNot { it.id == session.id } + session)
    }

    override suspend fun saveAlert(alert: SafetyAlert) = mutate { s ->
        s.copy(alerts = s.alerts.filterNot { it.id == alert.id } + alert)
    }

    /** One record, one atomic write: the file holds both or neither. */
    override suspend fun saveSessionAndAlert(session: SafetySession, alert: SafetyAlert) = mutate { s ->
        s.copy(
            sessions = s.sessions.filterNot { it.id == session.id } + session,
            alerts = s.alerts.filterNot { it.id == alert.id } + alert
        )
    }

    override suspend fun replaceAlert(old: SafetyAlertId, replacement: SafetyAlert) = mutate { s ->
        s.copy(alerts = s.alerts.filterNot { it.id == old || it.id == replacement.id } + replacement)
    }

    override suspend fun appendEvent(event: SafetyEvent) {
        eventFlow.emit(event)
    }

    override suspend fun reset() = mutex.withLock {
        withContext(ioDispatcher) { record.clear() }
        stored.value = StoredSafety.Empty
        loaded = true
        mutableStatus.value = SafetyStoreStatus.Ready
    }

    private suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        val outcome = withContext(ioDispatcher) {
            runCatching { record.read()?.let(StoredSafetyCodec::decode) ?: StoredSafety.Empty }
        }
        outcome.fold(
            onSuccess = { loadedRecord ->
                stored.value = retained(loadedRecord)
                mutableStatus.value = SafetyStoreStatus.Ready
            },
            onFailure = { e ->
                mutableStatus.value = when (e) {
                    is RecordFileException.KeyUnavailable -> SafetyStoreStatus.KeyUnavailable
                    else -> SafetyStoreStatus.Corrupt
                }
            }
        )
        loaded = true
    }

    private suspend fun mutate(change: (StoredSafety) -> StoredSafety) {
        ensureLoaded()
        mutex.withLock {
            if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
            val next = retained(change(stored.value))
            try {
                withContext(ioDispatcher) { record.write(StoredSafetyCodec.encode(next)) }
            } catch (e: Exception) {
                throw SafetyStorageException(e)
            }
            stored.value = next
        }
    }

    private fun retained(s: StoredSafety): StoredSafety {
        val (sessions, alerts) = retention.apply(s.sessions, s.alerts, clock.instant())
        return StoredSafety(sessions, alerts)
    }

    private companion object {
        const val KEY_ALIAS = "cirava.safety.v1"
        const val DIRECTORY = "safety"
        const val FILE_NAME = "safety.bin"
        const val ASSOCIATED_DATA = "cirava.safety.v1"
    }
}
