package com.cirava.app.features.messaging

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.ErrorState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.app.domain.messaging.PersonLabel

/**
 * How this person arranges the conversation on their phone — pin, mute, archive — who
 * is in it, and, for a direct conversation, the way out. Nothing here changes what
 * anyone else sees (docs/adr/0027).
 */
@Composable
fun ConversationSettingsScreen(
    host: MessagingHost,
    conversationId: ConversationId,
    onBack: () -> Unit,
    onLeft: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.detail.collectAsStateWithLifecycle()
    LifecycleStartEffect(host, conversationId) {
        host.screenStarted()
        host.select(conversationId)
        onStopOrDispose { host.screenStopped() }
    }
    // Leaving makes the conversation unavailable; that is the cue to go.
    var wasAvailable by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (state is ConversationDetailState.Content) wasAvailable = true
        else if (wasAvailable && state is ConversationDetailState.Unavailable) onLeft()
    }
    ConversationSettingsContent(
        state = state,
        onBack = onBack,
        onPinned = { host.setPinned(conversationId, it) },
        onMuted = { host.setMuted(conversationId, it) },
        onArchived = { host.setArchived(conversationId, it) },
        onLeave = { host.leave(conversationId) },
        onSetLabel = host::setLabel,
        modifier = modifier
    )
}

@Composable
fun ConversationSettingsContent(
    state: ConversationDetailState,
    onBack: () -> Unit,
    onPinned: (Boolean) -> Unit,
    onMuted: (Boolean) -> Unit,
    onArchived: (Boolean) -> Unit,
    onLeave: () -> Unit,
    onSetLabel: (AccountId, String) -> Unit,
    modifier: Modifier = Modifier
) {
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    var labelling by rememberSaveable { mutableStateOf<String?>(null) }
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState())) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("Conversation", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            when (state) {
                ConversationDetailState.Loading -> Unit
                ConversationDetailState.Unavailable -> ErrorState(title = MessagingCopy.UNAVAILABLE_TITLE, description = MessagingCopy.UNAVAILABLE_BODY)
                is ConversationDetailState.Content -> {
                    val view = state.view
                    val org = view.summary.organization
                    Text(MessagingCopy.title(view.summary, state.me, view.labels), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(horizontal = CiravaSpacing.lg))
                    Text(
                        if (view.summary.conversation.kind == ConversationKind.Direct) "A private conversation between the two of you." else "Everyone who is an active member of the circle. Anyone who joins later sees only what comes after they join.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs)
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                    SwitchRow("Pinned", "Keeps it at the top of your messages.", org.pinned, onPinned)
                    SwitchRow("Muted", "No notifications for new messages here. Security and safety alerts are never muted.", org.muted, onMuted)
                    SwitchRow("Archived", "Moves it out of the main list. Nothing is deleted and nobody is told.", org.archived, onArchived)
                    HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                    Text("People", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs))
                    view.participants.filter { it.state == ConversationMembershipState.Active }.forEach { m ->
                        val shown = MessagingCopy.person(m.accountId, state.me, view.labels)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            if (m.accountId != state.me) TextButton(onClick = { labelling = m.accountId.value }) { Text(if (view.labels[m.accountId] == null) "Name" else "Rename") }
                        }
                    }
                    if (view.summary.conversation.kind == ConversationKind.Direct && view.summary.membership.state == ConversationMembershipState.Active) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                        TextButton(onClick = { confirmLeave = true }, modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) {
                            Text("Leave conversation", color = MaterialTheme.colorScheme.error)
                        }
                    } else if (view.summary.conversation.kind == ConversationKind.Circle) {
                        Text("To leave this conversation, leave the circle.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm))
                    }
                    Text(MessagingCopy.PRIVATE_LIMITATION, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.lg))
                    labelling?.let { account ->
                        LabelDialog(current = view.labels[AccountId(account)], onDismiss = { labelling = null }, onSave = { onSetLabel(AccountId(account), it); labelling = null })
                    }
                }
            }
        }
    }
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Leave this conversation?") },
            text = { Text("You'll stop seeing it and its messages will be removed from this phone. The other person keeps their copy.") },
            confirmButton = { TextButton(onClick = { confirmLeave = false; onLeave() }) { Text("Leave") } },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row is the toggle, and one merged node for accessibility: "Pinned, on".
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)
            .semantics(mergeDescendants = true) { contentDescription = "$title, ${if (checked) "on" else "off"}" },
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** Messaging-wide choices: the only one today is whether a read is ever told to anyone. */
@Composable
fun MessagingSettingsScreen(host: MessagingHost, onBack: () -> Unit, onOpenNotifications: () -> Unit, modifier: Modifier = Modifier) {
    val state by host.settings.collectAsStateWithLifecycle()
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
            ) {
                com.cirava.app.core.design.component.BackLink("Messages", onClick = onBack)
                Text("Messaging", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            SwitchRow(MessagingCopy.READ_RECEIPTS_TITLE, MessagingCopy.READ_RECEIPTS_BODY, state.preferences.shareReadReceipts, host::setShareReadReceipts)
            HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
            TextButton(onClick = onOpenNotifications, modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) { Text("Notification settings") }
            Text(MessagingCopy.SYNC_LIMITATION, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.lg))
        }
    }
}
