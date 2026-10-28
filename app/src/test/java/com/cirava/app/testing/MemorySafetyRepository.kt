package com.cirava.app.testing

import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetyStorageException
import com.cirava.app.domain.safety.SafetyStoreStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/**
 * The repository contract in memory, for JVM tests of everything above it. [status]
 * is the test's to set: switching it away from Ready makes every write throw, the way
 * the Keystore-backed store does when its record cannot be trusted.
 */
class MemorySafetyRepository : SafetyRepository {
    private val sessions = MutableStateFlow<List<SafetySession>>(emptyList())
    private val alerts = MutableStateFlow<List<SafetyAlert>>(emptyList())
    private val mutableStatus = MutableStateFlow<SafetyStoreStatus>(SafetyStoreStatus.Ready)
    override val status: StateFlow<SafetyStoreStatus> = mutableStatus.asStateFlow()

    val appended = mutableListOf<SafetyEvent>()
    private val eventFlow = MutableSharedFlow<SafetyEvent>(extraBufferCapacity = 64)
    override val events: Flow<SafetyEvent> = eventFlow.asSharedFlow()

    fun setStatus(status: SafetyStoreStatus) { mutableStatus.value = status }

    /** Failure injection: the next N writes throw [SafetyStorageException] *before* changing anything. */
    var failNextWrites: Int = 0
    private fun writeGate() {
        if (mutableStatus.value != SafetyStoreStatus.Ready) throw SafetyStorageException()
        if (failNextWrites > 0) { failNextWrites -= 1; throw SafetyStorageException() }
    }

    override fun observeSessions(): Flow<List<SafetySession>> = sessions.map { it }
    override fun observeAlerts(): Flow<List<SafetyAlert>> = alerts.map { it }

    override suspend fun getSession(id: SafetySessionId): SafetySession? = sessions.value.firstOrNull { it.id == id }
    override suspend fun getSessions(): List<SafetySession> = sessions.value
    override suspend fun getAlert(id: SafetyAlertId): SafetyAlert? = alerts.value.firstOrNull { it.id == id }
    override suspend fun getAlerts(): List<SafetyAlert> = alerts.value

    override suspend fun saveSession(session: SafetySession) {
        writeGate()
        sessions.value = sessions.value.filterNot { it.id == session.id } + session
    }

    override suspend fun saveAlert(alert: SafetyAlert) {
        writeGate()
        alerts.value = alerts.value.filterNot { it.id == alert.id } + alert
    }

    override suspend fun saveSessionAndAlert(session: SafetySession, alert: SafetyAlert) {
        writeGate()
        sessions.value = sessions.value.filterNot { it.id == session.id } + session
        alerts.value = alerts.value.filterNot { it.id == alert.id } + alert
    }

    override suspend fun replaceAlert(old: SafetyAlertId, replacement: SafetyAlert) {
        writeGate()
        alerts.value = alerts.value.filterNot { it.id == old || it.id == replacement.id } + replacement
    }

    override suspend fun appendEvent(event: SafetyEvent) {
        appended += event
        eventFlow.emit(event)
    }

    override suspend fun reset() {
        sessions.value = emptyList()
        alerts.value = emptyList()
        mutableStatus.value = SafetyStoreStatus.Ready
    }
}
