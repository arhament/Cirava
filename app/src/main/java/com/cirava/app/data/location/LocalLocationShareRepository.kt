package com.cirava.app.data.location

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory, process-lifetime grant storage. **Local behaviour, not production
 * persistence** — the same standing as `LocalCircleRepository`. A grant is a consent
 * record; when the backend exists it becomes the authority and this becomes a cache.
 */
@Singleton
class LocalLocationShareRepository @Inject constructor() : LocationShareRepository {

    private val store = MutableStateFlow<Map<GrantId, LocationShareGrant>>(emptyMap())
    private val mutex = Mutex()

    override fun observeGrantsBy(granter: AccountId): Flow<List<LocationShareGrant>> =
        store.map { s -> s.values.filter { it.granter == granter }.sortedBy { it.createdAt } }.distinctUntilChanged()

    override fun observeGrantsTo(recipient: AccountId): Flow<List<LocationShareGrant>> =
        store.map { s -> s.values.filter { it.recipient == recipient }.sortedBy { it.createdAt } }.distinctUntilChanged()

    override suspend fun getGrant(id: GrantId): LocationShareGrant? = store.value[id]

    override suspend fun findGrant(circleId: CircleId, granter: AccountId, recipient: AccountId): LocationShareGrant? =
        store.value.values
            .filter { it.circleId == circleId && it.granter == granter && it.recipient == recipient }
            .maxByOrNull { it.createdAt }

    override suspend fun saveGrant(grant: LocationShareGrant) {
        mutex.withLock { store.update { it + (grant.id to grant) } }
    }
}
