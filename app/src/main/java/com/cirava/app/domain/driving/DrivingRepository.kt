package com.cirava.app.domain.driving

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Storage boundary. Whatever backs it keeps the record under device-bound
 * encryption, writes atomically, fails closed on corruption and applies
 * [DrivingRetentionPolicy]. Local in Phase 9: this phone's record only.
 */
interface DrivingRepository {
    val status: StateFlow<DrivingStoreStatus>
    val record: Flow<DrivingRecord>

    suspend fun get(): DrivingRecord

    /** Throws [DrivingStorageException] when the store is unavailable; nothing changes then. */
    suspend fun update(transform: (DrivingRecord) -> DrivingRecord)

    suspend fun appendEvent(event: DrivingEvent)
    val events: Flow<DrivingEvent>

    suspend fun reset()
}

class DrivingStorageException(cause: Throwable? = null) : Exception("Driving storage is unavailable", cause)

/**
 * Where interaction facts come from. The Android implementation registers a screen
 * receiver only while collecting and unregisters it when collection stops; the
 * domain sees a stream of kinds and nothing else.
 */
interface DeviceInteractionSource {
    fun interactions(): Flow<InteractionKind>
}

/**
 * The boundary a backend fills in: carrying driving state to the phones of the
 * people a grant allows, and a remote "X is driving" back. **No implementation and no
 * binding** — there is no server and no push (docs/adr/0024). Nothing here is
 * simulated by a second local account or a copied screen.
 */
interface DrivingSyncGateway {
    suspend fun publish(session: DrivingSession, audience: Set<AccountId>)
}
