package com.cirava.app.features.circles

import androidx.compose.ui.res.pluralStringResource
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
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
    onAskAssistant: (() -> Unit)? = null,
    onRename: (String) -> Unit = {}
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        when (state) {
            CircleDetailState.Loading -> Unit
            CircleDetailState.NotFound -> CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
                Text(stringResource(R.string.circle_detail_this_circle_no_longer_exists), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onBack) { Text(stringResource(R.string.circle_detail_back_to_circles)) }
            }
            is CircleDetailState.Content -> Content(
                state, now, innerPadding, onBack, onInvite, onLeave, onDissolve, onRemove, onConfirm, onChangeRole, onTransferOwnership, onAskAssistant, onRename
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
    onAskAssistant: (() -> Unit)?,
    onRename: (String) -> Unit
) {
    val circle = state.circle
    var renaming by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    if (renaming) RenameDialog(current = circle.displayName, onDismiss = { renaming = false }, onRename = { renaming = false; onRename(it) })
    // Leaving and dissolving are asked about first (found on the phone: one tap dissolved a circle
    // at once). Neither can be undone from this phone, and dissolving ends everyone's sharing in it.
    var confirming by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }
    confirming?.let { which ->
        val dissolving = which == "dissolve"
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(if (dissolving) R.string.circle_detail_dissolve_confirm_title else R.string.circle_detail_leave_confirm_title)) },
            text = { Text(stringResource(if (dissolving) R.string.circle_detail_dissolve_confirm_body else R.string.circle_detail_leave_confirm_body)) },
            confirmButton = {
                TextButton(onClick = { confirming = null; if (dissolving) onDissolve() else onLeave() }, modifier = Modifier.testTag("circle.confirm")) {
                    Text(stringResource(if (dissolving) R.string.circle_detail_dissolve_confirm else R.string.circle_detail_leave))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.action_cancel)) } }
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        com.cirava.app.core.design.component.BackLink(stringResource(R.string.circle_detail_circles), onClick = onBack)

        // Identity
        Text(circle.displayName, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(
            stringResource(R.string.circle_detail_kind_lifecycle, CircleCopy.kind(circle.kind, now).resolve(), CircleCopy.lifecycle(state.lifecycle).resolve()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (circle.kind is CircleKind.Temporary) {
            DegradedBanner(
                message = if (state.lifecycle == CircleLifecycle.Active) stringResource(R.string.circle_detail_this_circle_ends_on_its_own) else stringResource(R.string.circle_detail_this_circle_has_ended),
                detail = if (state.lifecycle == CircleLifecycle.Active)
                    stringResource(R.string.circle_detail_temporary_ends, CircleCopy.kind(circle.kind, now).resolve())
                else stringResource(R.string.circle_detail_nothing_in_it_is_shared_any_more)
            )
        }
        if (state.lifecycle == CircleLifecycle.Dissolved) {
            DegradedBanner(message = stringResource(R.string.circle_detail_this_circle_was_dissolved), detail = stringResource(R.string.circle_detail_nothing_in_it_is_shared_any_more))
        }
        if (onAskAssistant != null && state.lifecycle == CircleLifecycle.Active) {
            OutlinedButton(onClick = onAskAssistant) { Text(stringResource(R.string.circle_detail_ask_about_this_circle)) }
        }

        HorizontalDivider()

        // People
        Section(stringResource(R.string.circle_detail_people))
        state.members.forEach { row ->
            MemberRowView(row, onRemove, onConfirm, onChangeRole, onTransferOwnership)
        }
        if (state.canInvite.isAllowed) {
            OutlinedButton(onClick = onInvite) { Text(stringResource(R.string.circle_detail_invite_people)) }
        }
        if (state.pendingInvitations.isNotEmpty()) {
            Text(
                pluralStringResource(R.plurals.circle_detail_pending_invitations, state.pendingInvitations.size, state.pendingInvitations.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HorizontalDivider()

        // What is shared — read from real grants, in both directions, never from roles.
        Section(stringResource(R.string.circle_detail_what_is_shared))
        if (state.sharing.isEmpty()) {
            Text(
                stringResource(R.string.circle_detail_no_location_shared) +
                    if (state.members.count { !it.isMe } == 0) stringResource(R.string.circle_detail_you_re_the_only_person_here_and_being_in)
                    else stringResource(R.string.circle_detail_being_in_a_circle_never_shares_anything),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            state.sharing.forEach { row ->
                val line = stringResource(R.string.circle_detail_person_line, com.cirava.app.domain.identity.PersonNames.of(row.member), CircleCopy.sharing(row).resolve())
                Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { contentDescription = line })
            }
        }
        // Driving mode, for the members who chose to let this circle see it — the fact, never where.
        state.driving.forEach { d ->
            val line = stringResource(
                R.string.circle_detail_person_line,
                com.cirava.app.domain.identity.PersonNames.of(d.accountId),
                if (d.active) stringResource(R.string.circle_detail_driving_since, d.since?.let { CircleCopy.clock(it) } ?: "")
                else stringResource(R.string.circle_detail_not_driving)
            )
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { contentDescription = line })
        }
        Text(
            stringResource(R.string.circle_detail_choosing_to_share_and_seeing_who_looked),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()

        // What I can do — the evaluator's real decisions
        Section(stringResource(R.string.circle_detail_what_you_can_do_here))
        state.permissions.forEach { row ->
            val actionText = CircleCopy.action(row.action).resolve()
            val decisionText = CircleCopy.decision(row.decision).resolve()
            val rowDescription = stringResource(R.string.circle_detail_person_line, actionText, decisionText)
            Column(modifier = Modifier.semantics { contentDescription = rowDescription }) {
                Text(actionText, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(decisionText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        HorizontalDivider()

        // Actions — only the ones the evaluator allows are enabled, and denials say why.
        Section(stringResource(R.string.circle_detail_actions))
        val leave = state.permissions.first { it.action == Action.LeaveCircle }.decision
        val dissolve = state.permissions.first { it.action == Action.DissolveCircle }.decision
        val rename = state.permissions.first { it.action == Action.UpdateCircle }.decision
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            if (rename.isAllowed) {
                OutlinedButton(onClick = { renaming = true }, modifier = Modifier.testTag("circle.rename")) { Text(stringResource(R.string.circle_detail_rename)) }
            }
            OutlinedButton(onClick = { confirming = "leave" }, enabled = leave.isAllowed) { Text(stringResource(R.string.circle_detail_leave)) }
            if (dissolve.isAllowed) {
                Button(onClick = { confirming = "dissolve" }) { Text(stringResource(R.string.circle_detail_dissolve_circle)) }
            }
        }
        if (leave is Decision.Denied) {
            Text(CircleCopy.decision(leave).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The circle's name, edited in place. Its limits are the server's: 1 to 60 characters. */
@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(current) }
    val trimmed = name.trim()
    val ok = trimmed.length in 1..60 && trimmed != current
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.circle_detail_rename_title)) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = name, onValueChange = { name = it.take(60) }, singleLine = true,
                label = { Text(stringResource(R.string.circle_detail_rename_field)) },
                modifier = Modifier.testTag("circle.rename.field")
            )
        },
        confirmButton = { TextButton(onClick = { onRename(trimmed) }, enabled = ok) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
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
    val label = stringResource(
        R.string.circle_detail_member_label,
        if (row.isMe) stringResource(R.string.circle_detail_you) else com.cirava.app.domain.identity.PersonNames.of(m.accountId),
        CircleCopy.role(m.role).resolve(),
        CircleCopy.membershipState(m.state).resolve()
    )
    Column(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
            if (m.state == MembershipState.Pending && row.canRemove.isAllowed) {
                TextButton(onClick = { onConfirm(m.accountId) }) { Text(stringResource(R.string.circle_detail_confirm)) }
            }
            if (row.canChangeRole.isAllowed) {
                val next = if (m.role == Role.Admin) Role.Member else Role.Admin
                TextButton(onClick = { onChangeRole(m.accountId, next) }) {
                    Text(if (next == Role.Admin) stringResource(R.string.circle_detail_make_admin) else stringResource(R.string.circle_detail_make_member))
                }
            }
            if (row.canTransferOwnership.isAllowed) {
                TextButton(onClick = { onTransferOwnership(m.accountId) }) { Text(stringResource(R.string.circle_detail_make_owner)) }
            }
            if (row.canRemove.isAllowed) {
                TextButton(onClick = { onRemove(m.accountId) }) { Text(stringResource(R.string.circle_detail_remove)) }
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
    val circle = Circle(id, stringResource(R.string.circle_detail_family), CircleKind.Permanent, me, now)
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
