package com.cirava.app.domain.location.share

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow

/**
 * Storage for grants. Grants are consent records: the implementation must never
 * drop one silently, and the backend, when it exists, is the authority.
 */
interface LocationShareRepository {
    fun observeGrantsBy(granter: AccountId): Flow<List<LocationShareGrant>>
    fun observeGrantsTo(recipient: AccountId): Flow<List<LocationShareGrant>>

    suspend fun getGrant(id: GrantId): LocationShareGrant?
    suspend fun findGrant(circleId: CircleId, granter: AccountId, recipient: AccountId): LocationShareGrant?
    suspend fun saveGrant(grant: LocationShareGrant)
}
