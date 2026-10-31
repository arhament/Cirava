package com.cirava.app.features.circles

import com.cirava.app.data.circle.CircleSyncState
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/**
 * What the circle screens need from whoever drives them. `CirclesViewModel` is the
 * production implementation; the navigation host depends only on this, so it can be
 * composed in a test with a hand-built implementation and no DI.
 */
interface CirclesHost {
    val overview: StateFlow<CirclesOverviewState>
    /** Whether what is shown is what the server currently says (docs/adr/0034). */
    val syncState: StateFlow<CircleSyncState>
    val detail: StateFlow<CircleDetailState>
    val message: StateFlow<CirclesMessage?>
    val created: StateFlow<CircleId?>

    fun now(): Instant

    fun select(circleId: CircleId)
    fun clearMessage()
    fun consumeCreated()

    fun createCircle(displayName: String, kind: CircleKind)
    fun leave(circleId: CircleId)
    fun dissolve(circleId: CircleId)
    fun rename(circleId: CircleId, displayName: String)
    fun remove(circleId: CircleId, target: AccountId)
    fun confirm(circleId: CircleId, target: AccountId)
    fun changeRole(circleId: CircleId, target: AccountId, role: Role)
    fun transferOwnership(circleId: CircleId, target: AccountId)
    fun createInvitationLink(circleId: CircleId)
    fun revokeInvitation(invitationId: InvitationId)
    /** Redeems a pasted invitation link or token. */
    fun join(linkOrToken: String)
    /** Asks the server again; a no-op without a backend. */
    fun refresh()
}
