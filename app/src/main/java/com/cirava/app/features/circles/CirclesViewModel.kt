package com.cirava.app.features.circles

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Invitation
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationState
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.data.circle.CircleSyncState
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.domain.circle.CircleCommands
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.share.GrantPolicy
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareRepository
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import javax.inject.Inject

/** One circle as the overview shows it: what it is, what I am in it, when it ends. */
data class CircleSummary(
    val circle: Circle,
    val lifecycle: CircleLifecycle,
    val myRole: Role,
    val myMembership: Membership
)

sealed interface CirclesOverviewState {
    data object NoSession : CirclesOverviewState
    data object Loading : CirclesOverviewState
    data class Content(val circles: List<CircleSummary>) : CirclesOverviewState
}

data class MemberRow(
    val membership: Membership,
    val isMe: Boolean,
    val canRemove: Decision,
    val canChangeRole: Decision,
    val canTransferOwnership: Decision
)

/**
 * The real sharing relationship between me and one other active member, in both
 * directions. Read from grants, never from roles: an owner with no grant sees nothing.
 */
data class SharingRow(
    val member: AccountId,
    val iShareWithThem: LocationShareGrant?,
    val theyShareWithMe: LocationShareGrant?
)

/** An action on the circle itself, with the evaluator's own answer and reason. */
data class PermissionRow(val action: Action, val decision: Decision)

sealed interface CircleDetailState {
    data object Loading : CircleDetailState
    data object NotFound : CircleDetailState
    data class Content(
        val circle: Circle,
        val lifecycle: CircleLifecycle,
        val me: Membership?,
        val members: List<MemberRow>,
        val permissions: List<PermissionRow>,
        val pendingInvitations: List<Invitation>,
        val sharing: List<SharingRow>,
        val canInvite: Decision,
        val canRevokeInvitation: (Invitation) -> Decision,
        /** Members who let this circle see their driving mode, as the server last answered. */
        val driving: List<com.cirava.app.domain.driving.MemberDriving> = emptyList()
    ) : CircleDetailState
}

sealed interface CirclesMessage {
    data class Failure(val error: CircleError) : CirclesMessage
    data class Success(val text: UiText) : CirclesMessage
    /** Refused before anything reached the circle, in Cirava's own words. */
    data class Invalid(val text: UiText) : CirclesMessage
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CirclesViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val repository: CircleRepository,
    private val commands: CircleCommands,
    private val grants: LocationShareRepository,
    private val clock: Clock,
    private val sync: CircleSyncSource,
    private val drivingPresence: java.util.Optional<com.cirava.app.domain.driving.DrivingPresenceGateway> = java.util.Optional.empty(),
    /**
     * The server's grants. "What is shared" read only the local grant store, which the location service never fills,
     * so it said nobody shared while both people did (two phones, 2026-11-28). When the server has answered, its
     * answer is used; before that, or without a backend, the local store.
     */
    private val serverGrants: com.cirava.app.data.location.cloud.ServerGrantSource = com.cirava.app.data.location.cloud.ServerGrantSource.None
) : ViewModel(), CirclesHost {

    override val syncState: StateFlow<CircleSyncState> = sync.state

    override fun now(): Instant = clock.instant()

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    override val overview: StateFlow<CirclesOverviewState> = subject
        .flatMapLatest { account ->
            if (account == null) flowOf(CirclesOverviewState.NoSession)
            else repository.observeCirclesFor(account).flatMapLatest { list -> summaries(account, list) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CirclesOverviewState.Loading)

    private val selected = MutableStateFlow<CircleId?>(null)
    private val circleDriving = MutableStateFlow<Map<CircleId, List<com.cirava.app.domain.driving.MemberDriving>>>(emptyMap())

    /** Asks the server who in [circleId] shares driving mode with it; an unreachable server keeps the last answer. */
    private fun refreshDriving(circleId: CircleId) {
        val gateway = drivingPresence.orElse(null) ?: return
        viewModelScope.launch {
            runCatching { gateway.circle(circleId) }.getOrNull()?.let { list -> circleDriving.value = circleDriving.value + (circleId to list) }
        }
    }

    override val detail: StateFlow<CircleDetailState> = combine(selected, subject) { id, account -> id to account }
        .flatMapLatest { (id, account) ->
            if (id == null || account == null) flowOf(CircleDetailState.NotFound)
            else combine(
                repository.observeCircle(id),
                repository.observeMemberships(id),
                repository.observeInvitations(id),
                combine(grants.observeGrantsBy(account), serverGrants.givenGrants) { local, server -> server?.given ?: local },
                combine(grants.observeGrantsTo(account), serverGrants.givenGrants) { local, server -> server?.received ?: local }
            ) { circle, members, invites, given, received ->
                if (circle == null) CircleDetailState.NotFound
                else detail(account, circle, members, invites, given, received)
            }
        }
        .combine(circleDriving) { d, driving -> if (d is CircleDetailState.Content) d.copy(driving = driving[d.circle.id].orEmpty()) else d }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CircleDetailState.Loading)

    private val messageFlow = MutableStateFlow<CirclesMessage?>(null)
    override val message: StateFlow<CirclesMessage?> = messageFlow.asStateFlow()

    private val createdFlow = MutableStateFlow<CircleId?>(null)
    override val created: StateFlow<CircleId?> = createdFlow.asStateFlow()

    override fun select(circleId: CircleId) {
        selected.value = circleId
        viewModelScope.launch { commands.reconcileExpiry(circleId) }
        refreshDriving(circleId)
    }

    override fun refresh() {
        viewModelScope.launch { sync.refresh() }
        selected.value?.let(::refreshDriving)
    }

    /** A pasted link or bare token; the server decides what it opens. */
    override fun join(linkOrToken: String) = act(res(R.string.circles_vm_joined)) { me ->
        val token = InvitationLink.parse(linkOrToken) ?: run {
            messageFlow.value = CirclesMessage.Invalid(res(R.string.circles_vm_not_an_invitation_link))
            return@act null
        }
        commands.join(me, token).also { outcome -> if (outcome is CircleOutcome.Ok) createdFlow.value = outcome.value.circleId }
    }

    override fun clearMessage() {
        messageFlow.value = null
    }

    override fun consumeCreated() {
        createdFlow.value = null
    }

    override fun createCircle(displayName: String, kind: CircleKind) = act { me ->
        commands.create(me, displayName, kind).also { outcome ->
            if (outcome is CircleOutcome.Ok) createdFlow.value = outcome.value.id
        }
    }

    override fun dissolve(circleId: CircleId) = act(res(R.string.circles_vm_dissolved)) { me -> commands.dissolve(me, circleId) }
    override fun rename(circleId: CircleId, displayName: String) = act(res(R.string.circles_vm_renamed)) { me -> commands.rename(me, circleId, displayName) }
    override fun leave(circleId: CircleId) = act(res(R.string.circles_vm_left)) { me -> commands.leave(me, circleId) }
    override fun remove(circleId: CircleId, target: AccountId) = act(res(R.string.circles_vm_member_removed)) { me -> commands.remove(me, circleId, target) }
    override fun confirm(circleId: CircleId, target: AccountId) = act(res(R.string.circles_vm_member_confirmed)) { me -> commands.confirm(me, circleId, target) }
    override fun changeRole(circleId: CircleId, target: AccountId, role: Role) = act(res(R.string.circles_vm_role_updated)) { me -> commands.changeRole(me, circleId, target, role) }
    override fun transferOwnership(circleId: CircleId, target: AccountId) = act(res(R.string.circles_vm_ownership_transferred)) { me -> commands.transferOwnership(me, circleId, target) }
    override fun createInvitationLink(circleId: CircleId) = act(res(R.string.circles_vm_invitation_created)) { me -> commands.createInvitationLink(me, circleId) }
    override fun revokeInvitation(invitationId: InvitationId) = act(res(R.string.circles_vm_invitation_revoked)) { me -> commands.revokeInvitation(me, invitationId) }

    private fun act(successText: UiText? = null, operation: suspend (AccountId) -> CircleOutcome<*>?) {
        viewModelScope.launch {
            val me = subject.value ?: return@launch
            when (val outcome = operation(me)) {
                is CircleOutcome.Ok -> if (successText != null) messageFlow.value = CirclesMessage.Success(successText)
                is CircleOutcome.Err -> messageFlow.value = CirclesMessage.Failure(outcome.error)
                null -> Unit
            }
        }
    }

    private fun summaries(account: AccountId, list: List<Circle>) =
        combine(list.map { circle -> repository.observeMemberships(circle.id).map { circle to it } }) { pairs ->
            val now = clock.instant()
            CirclesOverviewState.Content(
                pairs.mapNotNull { (circle, members) ->
                    val mine = members.firstOrNull { it.accountId == account } ?: return@mapNotNull null
                    CircleSummary(circle, CircleLifecyclePolicy.evaluate(circle, now), mine.role, mine)
                }
            )
        }.let { if (list.isEmpty()) flowOf(CirclesOverviewState.Content(emptyList())) else it }

    private fun detail(
        account: AccountId,
        circle: Circle,
        members: List<Membership>,
        invites: List<Invitation>,
        given: List<LocationShareGrant>,
        received: List<LocationShareGrant>
    ): CircleDetailState.Content {
        val now = clock.instant()
        val me = members.firstOrNull { it.accountId == account }
        val circleRes = Resource.CircleResource(circle.id)
        fun decide(action: Action, resource: Resource, target: Membership? = null) =
            PermissionEvaluator.evaluate(account, action, resource, AuthorizationContext(circle, me, target, now))

        val rows = members
            .filter { !it.state.isTerminal }
            .map { m ->
                val res = Resource.MemberResource(circle.id, m.accountId)
                MemberRow(
                    membership = m,
                    isMe = m.accountId == account,
                    canRemove = decide(Action.RemoveMember, res, m),
                    canChangeRole = decide(Action.ChangeMemberRole, res, m),
                    canTransferOwnership = decide(Action.TransferOwnership, res, m)
                )
            }
        val permissions = listOf(Action.ViewMembers, Action.InviteMember, Action.UpdateCircle, Action.LeaveCircle, Action.DissolveCircle)
            .map { PermissionRow(it, decide(it, circleRes)) }
        val pending = invites.filter { it.state == InvitationState.Pending && !it.isExpiredAt(now) }

        // Sharing is only meaningful between two active members of an active circle;
        // a grant to someone who has since been removed is shown as no sharing at all.
        val circleActive = CircleLifecyclePolicy.isActive(circle, now)
        fun effective(list: List<LocationShareGrant>, other: AccountId, pick: (LocationShareGrant) -> AccountId) =
            list.firstOrNull { it.circleId == circle.id && pick(it) == other && GrantPolicy.isEffective(it, now) }
        val sharing = if (!circleActive || me?.state != MembershipState.Active) emptyList() else members
            .filter { it.accountId != account && it.state == MembershipState.Active }
            .map { m ->
                SharingRow(
                    member = m.accountId,
                    iShareWithThem = effective(given, m.accountId) { it.recipient },
                    theyShareWithMe = effective(received, m.accountId) { it.granter }
                )
            }

        return CircleDetailState.Content(
            circle = circle,
            lifecycle = CircleLifecyclePolicy.evaluate(circle, now),
            me = me,
            members = rows,
            permissions = permissions,
            pendingInvitations = pending,
            sharing = sharing,
            canInvite = decide(Action.InviteMember, circleRes),
            canRevokeInvitation = { inv ->
                decide(Action.RevokeInvitation, Resource.InvitationResource(circle.id, inv.id, inv.inviter))
            }
        )
    }
}
