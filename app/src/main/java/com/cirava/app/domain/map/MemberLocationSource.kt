package com.cirava.app.domain.map

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Where other people's locations would come from. Whatever implements this must have
 * already run the evaluator for each entry; the presenter re-checks the decision and
 * suppresses anything not `Allowed`.
 *
 * The production implementation is the location cloud's cache of what the server said
 * this person may see (`data/location/cloud/RemoteLocationRepository`, docs/adr/0038);
 * [NoMemberLocations] remains for builds without a backend and for tests.
 */
fun interface MemberLocationSource {
    fun observe(subject: AccountId): Flow<List<MemberLocation>>
}

/** No backend on this build: the honest answer is an empty list, never a placeholder. */
object NoMemberLocations : MemberLocationSource {
    override fun observe(subject: AccountId): Flow<List<MemberLocation>> = flowOf(emptyList())
}
