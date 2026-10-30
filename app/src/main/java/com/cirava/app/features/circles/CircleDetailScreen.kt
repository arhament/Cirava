package com.cirava.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant

/**
 * The mental model, top to bottom: what this circle is → who is in it → what is
 * shared → what I may do here, in the evaluator's own words → the actions.
 *
 * "What is shared" is an honest reserved area. It says nothing is shared yet rather
 * than showing a map preview of something that does not exist.
 */
@Composable
fun CircleDetailScreen(
    state: CircleDetailState,
    now: Instant,
    onBack: () -> Unit,
    onInvite: () -> Unit,
    onLeave: () -> Unit,
    onDissolve: () -> Unit,
    onRemove: (AccountId) -> Unit,
    onConfirm: (AccountId) -> Unit,
    onChangeRole: (AccountId, Role) -> Unit,
    onTransferOwnership: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the assistant about this circle; null where this build has none, and then nothing is offered. */
    onAskAssistant: (() -> Unit)? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        when (state) {
            CircleDetailState.Loading -> Unit
            CircleDetailState.NotFound -> CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
                Text("This circle no longer exists", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onBack) { Text("Back to circles") }
            }
            is CircleDetailState.Content -> Content(
                state, now, innerPadding, onBack, onInvite, onLeave, onDissolve, onRemove, onConfirm, onChangeRole, onTransferOwnership, onAskAssistant
            )
        }
    }
}

@Composable
private fun Content(
    state: CircleDetailState.Content,
    now: Instant,
    innerPadding: androidx.compose.foundation.layout.PaddingValues,
    onBack: () -> Unit,
    onInvite: () -> Unit,
    onLeave: () -> Unit,
    onDissolve: () -> Unit,
    onRemove: (AccountId) -> Unit,
    onConfirm: (AccountId) -> Unit,
    onChangeRole: (AccountId, Role) -> Unit,
    onTransferOwnership: (AccountId) -> Unit,
    onAskAssistant: (() -> Unit)?
) {
    val circle = state.circle
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        com.cirava.app.core.design.component.BackLink("Circles", onClick = onBack)

        // Identity
        Text(circle.displayName, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(
            "${CircleCopy.kind(circle.kind, now)} · ${CircleCopy.lifecycle(state.lifecycle)}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (circle.kind is CircleKind.Temporary) {
            DegradedBanner(
                message = if (state.lifecycle == CircleLifecycle.Active) "This circle ends on its own" else "This circle has ended",
                detail = if (state.lifecycle == CircleLifecycle.Active)
                    "${CircleCopy.kind(circle.kind, now)}. When it ends, everyone's membership ends with it."
                else "Nothing in it is shared any more."
            )
        }
        if (state.lifecycle == CircleLifecycle.Dissolved) {
            DegradedBanner(message = "This circle was dissolved", detail = "Nothing in it is shared any more.")
        }
        if (onAskAssistant != null && state.lifecycle == CircleLifecycle.Active) {
            OutlinedButton(onClick = onAskAssistant) { Text("Ask about this circle") }
        }

        HorizontalDivider()

        // People
        Section("People")
        state.members.forEach { row ->
            MemberRowView(row, onRemove, onConfirm, onChangeRole, onTransferOwnership)
        }
        if (state.canInvite.isAllowed) {
            OutlinedButton(onClick = onInvite) { Text("Invite people") }
        }
        if (state.pendingInvitations.isNotEmpty()) {
            Text(
                "${state.pendingInvitations.size} pending invitation${if (state.pendingInvitations.size == 1) "" else "s"}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HorizontalDivider()

        // What is shared — read from real grants, in both directions, never from roles.
        Section("What is shared")
        if (state.sharing.isEmpty()) {
            Text(
                "No location is being shared." +
                    if (state.members.count { !it.isMe } == 0) " You're the only person here — and being in a circle never shares anything by itself."
                    else " Being in a circle never shares anything by itself; each person chooses, per person.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            state.sharing.forEach { row ->
                val line = "${com.cirava.app.domain.identity.PersonNames.of(row.member)}: ${CircleCopy.sharing(row)}"
                Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { contentDescription = line })
            }
        }
        Text(
            "Choosing to share, and seeing who looked, arrive with the Cirava service — not yet.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()

        // What I can do — the evaluator's real decisions
        Section("What you can do here")
        state.permissions.forEach { row ->
            Column(modifier = Modifier.semantics { contentDescription = "${CircleCopy.action(row.action)}: ${CircleCopy.decision(row.decision)}" }) {
                Text(CircleCopy.action(row.action), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(CircleCopy.decision(row.decision), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        HorizontalDivider()

        // Actions — only the ones the evaluator allows are enabled, and denials say why.
        Section("Actions")
        val leave = state.permissions.first { it.action == Action.LeaveCircle }.decision
        val dissolve = state.permissions.first { it.action == Action.DissolveCircle }.decision
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            OutlinedButton(onClick = onLeave, enabled = leave.isAllowed) { Text("Leave") }
            if (dissolve.isAllowed) {
                Button(onClick = onDissolve) { Text("Dissolve circle") }
            }
        }
        if (leave is Decision.Denied) {
            Text(CircleCopy.decision(leave), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun MemberRowView(
    row: MemberRow,
    onRemove: (AccountId) -> Unit,
    onConfirm: (AccountId) -> Unit,
    onChangeRole: (AccountId, Role) -> Unit,
    onTransferOwnership: (AccountId) -> Unit
) {
    val m = row.membership
    val label = (if (row.isMe) "You" else com.cirava.app.domain.identity.PersonNames.of(m.accountId)) +
        " · ${CircleCopy.role(m.role)} · ${CircleCopy.membershipState(m.state)}"
    Column(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
            if (m.state == MembershipState.Pending && row.canRemove.isAllowed) {
                TextButton(onClick = { onConfirm(m.accountId) }) { Text("Confirm") }
            }
            if (row.canChangeRole.isAllowed) {
                val next = if (m.role == Role.Admin) Role.Member else Role.Admin
                TextButton(onClick = { onChangeRole(m.accountId, next) }) {
                    Text(if (next == Role.Admin) "Make admin" else "Make member")
                }
            }
            if (row.canTransferOwnership.isAllowed) {
                TextButton(onClick = { onTransferOwnership(m.accountId) }) { Text("Make owner") }
            }
            if (row.canRemove.isAllowed) {
                TextButton(onClick = { onRemove(m.accountId) }) { Text("Remove") }
            }
        }
    }
}

@Preview(name = "Detail · owner · light", showBackground = true)
@Composable
private fun DetailPreview() {
    val now = Instant.parse("2026-09-15T12:00:00Z")
    val me = AccountId("acct_me")
    val other = AccountId("acct_sara")
    val id = CircleId("c1")
    val circle = Circle(id, "Family", CircleKind.Permanent, me, now)
    val mine = Membership(id, me, Role.Owner, MembershipState.Active, now, now)
    val theirs = Membership(id, other, Role.Member, MembershipState.Active, now, now)
    CiravaTheme {
        CircleDetailScreen(
            state = CircleDetailState.Content(
                circle = circle, lifecycle = CircleLifecycle.Active, me = mine,
                members = listOf(
                    MemberRow(mine, true, Decision.Denied(DenialReason.CannotActOnSelf), Decision.Denied(DenialReason.CannotActOnSelf), Decision.Denied(DenialReason.CannotActOnSelf)),
                    MemberRow(theirs, false, Decision.Allowed(Basis.OwnerRole), Decision.Allowed(Basis.OwnerRole), Decision.Allowed(Basis.OwnerRole))
                ),
                permissions = listOf(
                    PermissionRow(Action.ViewMembers, Decision.Allowed(Basis.ActiveMembership)),
                    PermissionRow(Action.InviteMember, Decision.Allowed(Basis.OwnerRole)),
                    PermissionRow(Action.UpdateCircle, Decision.Allowed(Basis.OwnerRole)),
                    PermissionRow(Action.LeaveCircle, Decision.Denied(DenialReason.OwnerMustTransferFirst)),
                    PermissionRow(Action.DissolveCircle, Decision.Allowed(Basis.OwnerRole))
                ),
                pendingInvitations = emptyList(),
                sharing = listOf(SharingRow(other, iShareWithThem = null, theyShareWithMe = null)),
                canInvite = Decision.Allowed(Basis.OwnerRole),
                canRevokeInvitation = { Decision.Allowed(Basis.OwnerRole) }
            ),
            now = now, onBack = {}, onInvite = {}, onLeave = {}, onDissolve = {},
            onRemove = {}, onConfirm = {}, onChangeRole = { _, _ -> }, onTransferOwnership = {}
        )
    }
}
