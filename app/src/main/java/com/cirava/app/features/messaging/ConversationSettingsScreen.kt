package com.cirava.app.features.messaging

import androidx.compose.ui.platform.testTag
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
import androidx.compose.runtime.collectAsState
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
    var reportingAccount by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    var blockingAccount by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
                    // Fixed when the dialog opens (see PersonScreen): true means it opened as Unblock.
                    var blockingWasBlocked by rememberSaveable { mutableStateOf(false) }
    val blocks = com.cirava.app.features.trust.rememberBlockDirectory()
    val blockedIds = blocks?.blocked?.collectAsStateWithLifecycle()?.value.orEmpty().map { it.account.value }.toSet()
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState())) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.conversation_settings_back)) }
                Text(stringResource(R.string.conversation_settings_conversation), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            when (state) {
                ConversationDetailState.Loading -> Unit
                ConversationDetailState.Unavailable -> ErrorState(title = MessagingCopy.UNAVAILABLE_TITLE.resolve(), description = MessagingCopy.UNAVAILABLE_BODY.resolve())
                is ConversationDetailState.Content -> {
                    val view = state.view
                    val org = view.summary.organization
                    Text(MessagingCopy.title(view.summary, state.me, view.labels).resolve(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(horizontal = CiravaSpacing.lg))
                    Text(
                        if (view.summary.conversation.kind == ConversationKind.Direct) stringResource(R.string.conversation_settings_a_private_conversation_between_the_two_o) else stringResource(R.string.conversation_settings_everyone_who_is_an_active_member_of_the),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs)
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                    SwitchRow(stringResource(R.string.conversation_settings_pinned), stringResource(R.string.conversation_settings_keeps_it_at_the_top_of_your_messages), org.pinned, onPinned)
                    SwitchRow(stringResource(R.string.conversation_settings_muted), stringResource(R.string.conversation_settings_no_notifications_for_new_messages_here_s), org.muted, onMuted)
                    SwitchRow(stringResource(R.string.conversation_settings_archived), stringResource(R.string.conversation_settings_moves_it_out_of_the_main_list_nothing_is), org.archived, onArchived)
                    HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                    Text(stringResource(R.string.conversation_settings_people), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs))
                    view.participants.filter { it.state == ConversationMembershipState.Active }.forEach { m ->
                        val shown = MessagingCopy.person(m.accountId, state.me, view.labels).resolve()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            if (m.accountId != state.me) TextButton(onClick = { labelling = m.accountId.value }) { Text(if (view.labels[m.accountId] == null) stringResource(R.string.conversation_settings_name) else stringResource(R.string.conversation_settings_rename)) }
                            if (m.accountId != state.me) {
                                val reportDescription = stringResource(R.string.report_person_action_description, shown)
                                TextButton(onClick = { reportingAccount = m.accountId.value to shown }, modifier = Modifier.testTag("conversation.report." + m.accountId.value).semantics { contentDescription = reportDescription }) {
                                    Text(stringResource(R.string.report_action))
                                }
                                val isBlocked = blockedIds.contains(m.accountId.value)
                                TextButton(onClick = { blockingWasBlocked = isBlocked; blockingAccount = m.accountId.value to shown }, modifier = Modifier.testTag("conversation.block." + m.accountId.value)) {
                                    Text(stringResource(if (isBlocked) R.string.unblock_action else R.string.block_action))
                                }
                            }
                        }
                    }
                    if (view.summary.conversation.kind == ConversationKind.Direct && view.summary.membership.state == ConversationMembershipState.Active) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
                        TextButton(onClick = { confirmLeave = true }, modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) {
                            Text(stringResource(R.string.conversation_settings_leave_conversation), color = MaterialTheme.colorScheme.error)
                        }
                    } else if (view.summary.conversation.kind == ConversationKind.Circle) {
                        Text(stringResource(R.string.conversation_settings_to_leave_this_conversation_leave_the_cir), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm))
                    }
                    Text(MessagingCopy.PRIVATE_LIMITATION.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.lg))
                    blockingAccount?.let { (account, shown) ->
                        val id = AccountId(account)
                        if (blockingWasBlocked) com.cirava.app.features.trust.UnblockDialog(id, shown, onDismiss = { blockingAccount = null }, directory = blocks)
                        else com.cirava.app.features.trust.BlockDialog(
                            id, shown, sharingLocationWithThem = false,
                            onDismiss = { blockingAccount = null },
                            onAlsoReport = { reportingAccount = account to shown },
                            directory = blocks
                        )
                    }
                    reportingAccount?.let { (account, shown) ->
                        val id = AccountId(account)
                        val photos by com.cirava.app.data.people.PersonPhotos.photos.collectAsState()
                        com.cirava.app.features.trust.ReportSheet(
                            subject = com.cirava.app.features.trust.ReportSubject.Person(
                                id, shown,
                                hasPhoto = photos.containsKey(account),
                                hasName = com.cirava.app.domain.identity.PersonNames.directory[id] != null
                            ),
                            onDismiss = { reportingAccount = null }
                        )
                    }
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
            title = { Text(stringResource(R.string.conversation_settings_leave_this_conversation)) },
            text = { Text(stringResource(R.string.conversation_settings_you_ll_stop_seeing_it_and_its_messages_w)) },
            confirmButton = { TextButton(onClick = { confirmLeave = false; onLeave() }) { Text(stringResource(R.string.conversation_settings_leave)) } },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.conversation_settings_cancel)) } }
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
                com.cirava.app.core.design.component.BackLink(stringResource(R.string.conversation_settings_messages), onClick = onBack)
                Text(stringResource(R.string.conversation_settings_messaging), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            // With the server connected, messages and read receipts do sync: "once messaging sync is available"
            // was out of date on every device that had one (found on the phone, 2026-11-23).
            val synced = host.remoteConnected
            SwitchRow(
                MessagingCopy.READ_RECEIPTS_TITLE.resolve(),
                (if (synced) MessagingCopy.READ_RECEIPTS_BODY_SYNCED else MessagingCopy.READ_RECEIPTS_BODY).resolve(),
                state.preferences.shareReadReceipts, host::setShareReadReceipts
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = CiravaSpacing.sm), color = MaterialTheme.colorScheme.outlineVariant)
            TextButton(onClick = onOpenNotifications, modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) { Text(stringResource(R.string.conversation_settings_notification_settings)) }
            if (!synced) {
                Text(MessagingCopy.SYNC_LIMITATION.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.lg))
            }
        }
    }
}
