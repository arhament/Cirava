package com.cirava.app.features.messaging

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
                com.cirava.app.core.design.component.BackLink("Messages", onClick = onBack)
                Text("New conversation", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = {}, enabled = false) { Text(" ") }
            }
            if (state.circles.isEmpty() && state.people.isEmpty()) {
                EmptyState(title = "Nobody to message yet", description = "Conversations happen inside your circles. Create one, or accept an invitation, and the people in it appear here.")
                return@Column
            }
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                if (state.circles.isNotEmpty()) {
                    item { Section("Circle conversations") }
                    items(state.circles, key = { "c-" + it.circle.id.value }) { option ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onOpenCircle(option.circle.id) }
                                .semantics { contentDescription = "Message ${option.circle.displayName}" }
                                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(option.circle.displayName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                Text(if (option.existing != null) "Everyone in the circle" else "Starts the circle's conversation", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                if (state.people.isNotEmpty()) {
                    item { Section("People you share a circle with") }
                    items(state.people, key = { "p-" + it.account.value }) { candidate ->
                        val shown = com.cirava.app.domain.identity.PersonNames.of(candidate.account, candidate.label?.label)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).clickable { onStartDirect(candidate.account) }.semantics { contentDescription = "Message $shown" }) {
                                Text(shown, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                Text(
                                    if (candidate.existing != null) "Open your conversation" else "Start a private conversation",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { labelling = candidate.account.value }) { Text(if (candidate.label == null) "Name" else "Rename") }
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
        title = { Text("Name on this phone") },
        text = {
            Column {
                Text("Only you see this name. It stays on this phone and is never shared.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = text, onValueChange = { if (it.length <= PersonLabel.MAX_LENGTH) text = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.padding(top = CiravaSpacing.sm))
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(if (text.isBlank()) "Clear" else "Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
