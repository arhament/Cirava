package com.cirava.app.data.place

import android.content.Context
import com.cirava.app.data.security.KeystoreRecordFile
import com.cirava.app.data.security.RecordFileException
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceRepository
import com.cirava.app.domain.place.PlaceStorageException
import com.cirava.app.domain.place.PlaceStoreStatus
import com.cirava.app.domain.place.PlaceVisibility
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Saved places on the Android Keystore (docs/adr/0015). The whole list is one
 * encrypted, atomically written record; it is read once, held in memory, and every
 * write persists the full list before the in-memory copy changes — so a failed write
 * never leaves memory ahead of disk.
 *
 * Fails closed: a record that cannot be authenticated or decoded puts the store in
 * [PlaceStoreStatus.Corrupt] (or [PlaceStoreStatus.KeyUnavailable]); nothing is read
 * or written until the person explicitly chooses [reset]. Corruption is never
 * "repaired" by overwriting, because the file may be someone's evidence of tampering.
 */
@Singleton
class KeystorePlaceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : PlaceRepository {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val mutex = Mutex()
    private val record = KeystoreRecordFile(
        context = context,
        directoryName = DIRECTORY,
        fileName = FILE_NAME,
        keyAlias = KEY_ALIAS,
        associatedDataLabel = ASSOCIATED_DATA
    )

    private val mutableStatus = MutableStateFlow<PlaceStoreStatus>(PlaceStoreStatus.Loading)
    override val status: StateFlow<PlaceStoreStatus> = mutableStatus.asStateFlow()

    private val places = MutableStateFlow<List<Place>>(emptyList())
    private var loaded = false

    override fun observePlacesFor(owner: AccountId): Flow<List<Place>> =
        places
            .onStart { ensureLoaded() }
            .map { list -> list.filter { PlaceVisibility.canView(owner, it) }.sortedBy { it.createdAt } }
            .distinctUntilChanged()

    override suspend fun getPlace(id: PlaceId): Place? {
        ensureLoaded()
        return places.value.firstOrNull { it.id == id }
    }

    override suspend fun savePlace(place: Place) = mutate { list ->
        list.filterNot { it.id == place.id } + place
    }

    override suspend fun deletePlace(id: PlaceId) = mutate { list -> list.filterNot { it.id == id } }

    override suspend fun reset() = mutex.withLock {
        withContext(ioDispatcher) { record.clear() }
        places.value = emptyList()
        loaded = true
        mutableStatus.value = PlaceStoreStatus.Ready
    }

    private suspend fun ensureLoaded() = mutex.withLock {
        if (loaded) return@withLock
        val outcome = withContext(ioDispatcher) {
            runCatching { record.read()?.let(StoredPlacesCodec::decode) ?: emptyList() }
        }
        outcome.fold(
            onSuccess = { list ->
                places.value = list
                mutableStatus.value = PlaceStoreStatus.Ready
            },
            onFailure = { e ->
                mutableStatus.value = when (e) {
                    is RecordFileException.KeyUnavailable -> PlaceStoreStatus.KeyUnavailable
                    else -> PlaceStoreStatus.Corrupt
                }
            }
        )
        loaded = true
    }

    private suspend fun mutate(change: (List<Place>) -> List<Place>) {
        ensureLoaded()
        mutex.withLock {
            if (mutableStatus.value != PlaceStoreStatus.Ready) throw PlaceStorageException()
            val next = change(places.value)
            try {
                withContext(ioDispatcher) { record.write(StoredPlacesCodec.encode(next)) }
            } catch (e: Exception) {
                throw PlaceStorageException(e)
            }
            places.value = next
        }
    }

    private companion object {
        const val KEY_ALIAS = "cirava.place.saved.v1"
        const val DIRECTORY = "places"
        const val FILE_NAME = "places.bin"
        const val ASSOCIATED_DATA = "cirava.place.saved.v1"
    }
}
