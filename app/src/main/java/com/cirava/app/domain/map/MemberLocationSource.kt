package com.cirava.app.domain.map

import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Where other people's locations would come from. Whatever implements this must have
 * already run the evaluator for each entry; the presenter re-checks the decision and
 * suppresses anything not `Allowed`.
 *
 * There is exactly one production implementation, [NoMemberLocations], because there
 * is no backend: no member location exists to show, so none is shown. Tests build
 * their own source to prove the authorization rule.
 */
fun interface MemberLocationSource {
    fun observe(subject: AccountId): Flow<List<MemberLocation>>
}

/** REQUIRES BACKEND. Until then the honest answer is an empty list, never a placeholder. */
object NoMemberLocations : MemberLocationSource {
    override fun observe(subject: AccountId): Flow<List<MemberLocation>> = flowOf(emptyList())
}
