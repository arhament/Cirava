package com.cirava.app.features.messaging

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.PersonLabel

/**
 * Where a conversation can start: a circle's own conversation, or a direct one with
 * someone the person shares an active circle with. Nothing is searched, nothing is
 * typed in; the relationship is the only door (docs/adr/0028).
 */
@Composable
fun NewConversationScreen(
    host: MessagingHost,
    onBack: () -> Unit,
    onOpened: (ConversationId) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.newConversation.collectAsStateWithLifecycle()
    val opened by host.opened.collectAsStateWithLifecycle()
    LaunchedEffect(opened) {
        val id = opened ?: return@LaunchedEffect
        host.consumeOpened()
        onOpened(id)
    }
    NewConversationContent(state, onBack, host::openCircleConversation, host::startDirect, host::setLabel, modifier)
}

@Composable
fun NewConversationContent(
    state: NewConversationState,
    onBack: () -> Unit,
    onOpenCircle: (CircleId) -> Unit,
    onStartDirect: (AccountId) -> Unit,
    onSetLabel: (AccountId, String) -> Unit,
    modifier: Modifier = Modifier
) {
    var labelling by rememberSaveable { mutableStateOf<String?>(null) }
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                com.cirava.app.core.design.component.BackLink(stringResource(R.string.new_conversation_messages), onClick = onBack)
                Text(stringResource(R.string.new_conversation_new_conversation), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            if (state.circles.isEmpty() && state.people.isEmpty()) {
                EmptyState(title = stringResource(R.string.new_conversation_nobody_to_message_yet), description = stringResource(R.string.new_conversation_conversations_happen_inside_your_circles))
                return@Column
            }
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                if (state.circles.isNotEmpty()) {
                    item { Section(stringResource(R.string.new_conversation_circle_conversations)) }
                    items(state.circles, key = { "c-" + it.circle.id.value }) { option ->
                        val messageCircleDescription = stringResource(R.string.new_conversation_message_someone, option.circle.displayName)
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onOpenCircle(option.circle.id) }
                                .semantics { contentDescription = messageCircleDescription }
                                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(option.circle.displayName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                Text(if (option.existing != null) stringResource(R.string.new_conversation_everyone_in_the_circle) else stringResource(R.string.new_conversation_starts_the_circle_s_conversation), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                if (state.people.isNotEmpty()) {
                    item { Section(stringResource(R.string.new_conversation_people_you_share_a_circle_with)) }
                    items(state.people, key = { "p-" + it.account.value }) { candidate ->
                        val shown = com.cirava.app.domain.identity.PersonNames.of(candidate.account, candidate.label?.label)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val messagePersonDescription = stringResource(R.string.new_conversation_message_someone, shown)
                            Column(modifier = Modifier.weight(1f).clickable { onStartDirect(candidate.account) }.semantics { contentDescription = messagePersonDescription }) {
                                Text(shown, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                Text(
                                    if (candidate.existing != null) stringResource(R.string.new_conversation_open_your_conversation) else stringResource(R.string.new_conversation_start_a_private_conversation),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { labelling = candidate.account.value }) { Text(if (candidate.label == null) stringResource(R.string.new_conversation_name) else stringResource(R.string.new_conversation_rename)) }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
    labelling?.let { account ->
        LabelDialog(
            current = state.labels[AccountId(account)],
            onDismiss = { labelling = null },
            onSave = { onSetLabel(AccountId(account), it); labelling = null }
        )
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm))
}

/** A local name for a person: what *you* call them on this phone. Never sent anywhere. */
@Composable
fun LabelDialog(current: PersonLabel?, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current?.label ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.new_conversation_name_on_this_phone)) },
        text = {
            Column {
                Text(stringResource(R.string.new_conversation_only_you_see_this_name_it_stays_on_this), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = text, onValueChange = { if (it.length <= PersonLabel.MAX_LENGTH) text = it }, singleLine = true, label = { Text(stringResource(R.string.new_conversation_name)) }, modifier = Modifier.padding(top = CiravaSpacing.sm))
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(if (text.isBlank()) stringResource(R.string.new_conversation_clear) else stringResource(R.string.new_conversation_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.new_conversation_cancel)) } }
    )
}
