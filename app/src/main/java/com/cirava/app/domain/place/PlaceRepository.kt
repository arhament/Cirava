package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Whether the store can be trusted right now. Surfaces must show the last two honestly. */
sealed interface PlaceStoreStatus {
    data object Loading : PlaceStoreStatus
    data object Ready : PlaceStoreStatus

    /** Stored bytes failed integrity or decoding. Nothing is read and nothing is written until [PlaceRepository.reset]. */
    data object Corrupt : PlaceStoreStatus

    /** The protecting key is gone (device credential change, platform invalidation). Same consequence as [Corrupt]. */
    data object KeyUnavailable : PlaceStoreStatus
}

sealed interface PlaceError {
    data object NotFound : PlaceError
    data object NotOwner : PlaceError
    data class InvalidInput(val message: String) : PlaceError

    /** Another place already is this owner's Home / School / Work; the person decides what to do with it. */
    data class KindTaken(val kind: PlaceKind, val existing: Place) : PlaceError

    /** The store refused to read or write. Never silently ignored, never retried into a half-state. */
    data object StorageUnavailable : PlaceError
}

sealed interface PlaceOutcome<out T> {
    data class Ok<T>(val value: T) : PlaceOutcome<T>
    data class Err(val error: PlaceError) : PlaceOutcome<Nothing>

    val isOk: Boolean get() = this is Ok
}

fun <T> PlaceOutcome<T>.getOrNull(): T? = (this as? PlaceOutcome.Ok)?.value
fun <T> PlaceOutcome<T>.errorOrNull(): PlaceError? = (this as? PlaceOutcome.Err)?.error

/**
 * Storage for places. Whatever backs it must keep them under device-bound
 * encryption, write atomically, and fail closed on corruption (ADR 0015).
 */
interface PlaceRepository {
    val status: StateFlow<PlaceStoreStatus>

    /** Every place [owner] may see, ordered by creation. Empty while loading or unavailable. */
    fun observePlacesFor(owner: AccountId): Flow<List<Place>>

    suspend fun getPlace(id: PlaceId): Place?

    /** Throws [PlaceStorageException] when the store is unavailable. */
    suspend fun savePlace(place: Place)

    suspend fun deletePlace(id: PlaceId)

    /** Discards a corrupt or unreadable store so a fresh one can be started. Only on explicit request. */
    suspend fun reset()
}

class PlaceStorageException(cause: Throwable? = null) : Exception("Place storage is unavailable", cause)
