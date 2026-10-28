package com.cirava.app.domain.safety

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Whether the store can be trusted right now. Surfaces must show the last two honestly. */
sealed interface SafetyStoreStatus {
    data object Loading : SafetyStoreStatus
    data object Ready : SafetyStoreStatus

    /** Stored bytes failed integrity or decoding. Nothing is read or written until [SafetyRepository.reset]. */
    data object Corrupt : SafetyStoreStatus

    /** The protecting key is gone. Same consequence as [Corrupt]. */
    data object KeyUnavailable : SafetyStoreStatus
}

/**
 * Storage boundary for safety sessions, alerts and their events. Whatever backs it
 * must keep records under device-bound encryption, write atomically, fail closed on
 * corruption and apply [SafetyRetentionPolicy] (docs/adr/0021).
 *
 * Local in Phase 8: this phone's records only. A remote implementation replaces it
 * behind `SafetySyncGateway` when a backend exists; nothing above changes.
 */
interface SafetyRepository {
    val status: StateFlow<SafetyStoreStatus>

    fun observeSessions(): Flow<List<SafetySession>>
    fun observeAlerts(): Flow<List<SafetyAlert>>

    suspend fun getSession(id: SafetySessionId): SafetySession?
    suspend fun getSessions(): List<SafetySession>
    suspend fun getAlert(id: SafetyAlertId): SafetyAlert?
    suspend fun getAlerts(): List<SafetyAlert>

    /** Throws [SafetyStorageException] when the store is unavailable. */
    suspend fun saveSession(session: SafetySession)
    suspend fun saveAlert(alert: SafetyAlert)

    /**
     * Both or neither: a missed session and the alert it raises are one fact and must land
     * in one write. Throws [SafetyStorageException] with nothing changed when the store is
     * unavailable (ADR 0021).
     */
    suspend fun saveSessionAndAlert(session: SafetySession, alert: SafetyAlert)

    /**
     * [replacement] takes the place of the alert stored as [old], in one write. Used when the server
     * already holds this phone's alert under another id — one missed check-in noticed by both the
     * sweep and the phone — so the phone adopts the server's record instead of showing two.
     * Throws [SafetyStorageException] with nothing changed when the store is unavailable.
     */
    suspend fun replaceAlert(old: SafetyAlertId, replacement: SafetyAlert)

    suspend fun appendEvent(event: SafetyEvent)

    /** Every event as it is appended, for the notification pipeline. Hot; late subscribers see only what follows. */
    val events: Flow<SafetyEvent>

    /** Discards a corrupt or unreadable store so a fresh one can be started. Only on explicit request. */
    suspend fun reset()
}

class SafetyStorageException(cause: Throwable? = null) : Exception("Safety storage is unavailable", cause)
