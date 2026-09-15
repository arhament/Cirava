package com.cirava.app.features.circles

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
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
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
        val canInvite: Decision,
        val canRevokeInvitation: (Invitation) -> Decision
    ) : CircleDetailState
}

sealed interface CirclesMessage {
    data class Failure(val error: CircleError) : CirclesMessage
    data class Success(val text: String) : CirclesMessage
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CirclesViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val repository: CircleRepository,
    private val circles: CircleService,
    private val memberships: MembershipService,
    private val invitations: InvitationService,
    private val clock: Clock
) : ViewModel(), CirclesHost {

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

    override val detail: StateFlow<CircleDetailState> = combine(selected, subject) { id, account -> id to account }
        .flatMapLatest { (id, account) ->
            if (id == null || account == null) flowOf(CircleDetailState.NotFound)
            else combine(
                repository.observeCircle(id),
                repository.observeMemberships(id),
                repository.observeInvitations(id)
            ) { circle, members, invites ->
                if (circle == null) CircleDetailState.NotFound
                else detail(account, circle, members, invites)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CircleDetailState.Loading)

    private val messageFlow = MutableStateFlow<CirclesMessage?>(null)
    override val message: StateFlow<CirclesMessage?> = messageFlow.asStateFlow()

    private val createdFlow = MutableStateFlow<CircleId?>(null)
    override val created: StateFlow<CircleId?> = createdFlow.asStateFlow()

    override fun select(circleId: CircleId) {
        selected.value = circleId
        viewModelScope.launch { circles.reconcileExpiry(circleId) }
    }

    override fun clearMessage() {
        messageFlow.value = null
    }

    override fun consumeCreated() {
        createdFlow.value = null
    }

    override fun createCircle(displayName: String, kind: CircleKind) = act { me ->
        circles.create(me, displayName, kind).also { outcome ->
            if (outcome is CircleOutcome.Ok) createdFlow.value = outcome.value.id
        }
    }

    override fun dissolve(circleId: CircleId) = act("Circle dissolved") { me -> circles.dissolve(me, circleId) }
    override fun leave(circleId: CircleId) = act("You left the circle") { me -> memberships.leave(me, circleId) }
    override fun remove(circleId: CircleId, target: AccountId) = act("Member removed") { me -> memberships.remove(me, circleId, target) }
    override fun confirm(circleId: CircleId, target: AccountId) = act("Member confirmed") { me -> memberships.confirm(me, circleId, target) }
    override fun changeRole(circleId: CircleId, target: AccountId, role: Role) = act("Role updated") { me -> memberships.changeRole(me, circleId, target, role) }
    override fun transferOwnership(circleId: CircleId, target: AccountId) = act("Ownership transferred") { me -> memberships.transferOwnership(me, circleId, target) }
    override fun createInvitationLink(circleId: CircleId) = act("Invitation created") { me -> invitations.create(me, circleId, recipient = null) }
    override fun revokeInvitation(invitationId: InvitationId) = act("Invitation revoked") { me -> invitations.revoke(me, invitationId) }

    private fun act(successText: String? = null, operation: suspend (AccountId) -> CircleOutcome<*>) {
        viewModelScope.launch {
            val me = subject.value ?: return@launch
            when (val outcome = operation(me)) {
                is CircleOutcome.Ok -> if (successText != null) messageFlow.value = CirclesMessage.Success(successText)
                is CircleOutcome.Err -> messageFlow.value = CirclesMessage.Failure(outcome.error)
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
        invites: List<Invitation>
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

        return CircleDetailState.Content(
            circle = circle,
            lifecycle = CircleLifecyclePolicy.evaluate(circle, now),
            me = me,
            members = rows,
            permissions = permissions,
            pendingInvitations = pending,
            canInvite = decide(Action.InviteMember, circleRes),
            canRevokeInvitation = { inv ->
                decide(Action.RevokeInvitation, Resource.InvitationResource(circle.id, inv.id, inv.inviter))
            }
        )
    }
}
