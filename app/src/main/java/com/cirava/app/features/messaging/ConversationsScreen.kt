package com.cirava.app.features.messaging

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.core.design.component.ErrorState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.service.ConversationSummary
import java.time.Instant

/**
 * Every conversation this person may see, pinned first, archived last, each with only
 * what they may read of it (docs/adr/0027). One calm line says where messages go on
 * this build; nothing here pretends a phone elsewhere was told anything.
 */
@Composable
fun ConversationsScreen(
    host: MessagingHost,
    onBack: (() -> Unit)?,
    onOpen: (ConversationId) -> Unit,
    onNew: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.conversations.collectAsStateWithLifecycle()
    LifecycleStartEffect(host) {
        host.screenStarted()
        onStopOrDispose { host.screenStopped() }
    }
    ConversationsContent(state, host.remoteConnected, onBack, onOpen, onNew, onOpenSettings, host::resetStore, modifier)
}

@Composable
fun ConversationsContent(
    state: ConversationsState,
    remoteConnected: Boolean,
    onBack: (() -> Unit)?,
    onOpen: (ConversationId) -> Unit,
    onNew: () -> Unit,
    onOpenSettings: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            com.cirava.app.core.design.component.ScreenHeader(title = stringResource(R.string.conversations_messages), onBack = onBack) {
                TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.conversations_settings)) }
                TextButton(onClick = onNew) { Text(stringResource(R.string.conversations_new)) }
            }
            when (state) {
                ConversationsState.NoSession -> CiravaStateContainer { Text(stringResource(R.string.conversations_sign_in_to_see_your_messages), style = MaterialTheme.typography.titleMedium) }
                ConversationsState.Loading -> Unit
                is ConversationsState.Unavailable -> ErrorState(
                    title = if (state.status == MessagingStoreStatus.KeyUnavailable) stringResource(R.string.conversations_messages_can_t_be_unlocked) else MessagingCopy.STORE_UNAVAILABLE_TITLE.resolve(),
                    description = MessagingCopy.STORE_UNAVAILABLE_BODY.resolve(),
                    retryLabel = stringResource(R.string.conversations_clear_conversations),
                    onRetry = onReset
                )
                is ConversationsState.Content -> ConversationList(state, remoteConnected, onOpen, onNew)
            }
        }
    }
}

@Composable
private fun ConversationList(state: ConversationsState.Content, remoteConnected: Boolean, onOpen: (ConversationId) -> Unit, onNew: () -> Unit) {
    val view = state.view
    val active = view.summaries.filterNot { it.organization.archived }
    val archived = view.summaries.filter { it.organization.archived }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    if (view.summaries.isEmpty()) {
        EmptyState(title = MessagingCopy.EMPTY_LIST_TITLE.resolve(), description = MessagingCopy.EMPTY_LIST_BODY.resolve(), actionLabel = stringResource(R.string.conversations_start_a_conversation), onAction = onNew)
        return
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        if (!remoteConnected) {
            item {
                Text(
                    MessagingCopy.SYNC_LIMITATION.resolve(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)
                )
            }
        }
        items(active, key = { it.id.value }) { summary ->
            ConversationRow(summary, state.me, view.labels, view.now, onOpen)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (archived.isNotEmpty()) {
            item {
                TextButton(onClick = { showArchived = !showArchived }, modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) {
                    Text(if (showArchived) stringResource(R.string.conversations_hide_archived, archived.size) else stringResource(R.string.conversations_archived_count, archived.size))
                }
            }
            if (showArchived) {
                items(archived, key = { it.id.value }) { summary ->
                    ConversationRow(summary, state.me, view.labels, view.now, onOpen)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
        item { Spacer(Modifier.height(CiravaSpacing.xl)) }
    }
}

@Composable
private fun ConversationRow(summary: ConversationSummary, me: AccountId, labels: Map<AccountId, PersonLabel>, now: Instant, onOpen: (ConversationId) -> Unit) {
    val title = MessagingCopy.title(summary, me, labels).resolve()
    val preview = MessagingCopy.preview(summary.lastMessage, me, labels, summary.conversation.kind == ConversationKind.Direct).resolve()
    val flags = buildList {
        if (summary.organization.pinned) add(stringResource(R.string.conversations_pinned))
        if (summary.organization.muted) add(stringResource(R.string.conversations_muted))
        if (summary.hasFailedSend) add(MessagingCopy.FAILED.resolve())
        if (!summary.conversation.isActive) add(stringResource(R.string.conversations_ended))
    }
    val description = buildString {
        append(title); append(". "); append(preview)
        if (summary.unread > 0) { append(". "); append(MessagingCopy.unread(summary.unread).resolve()) }
        flags.forEach { append(". "); append(it) }
    }
    Surface(
        color = if (summary.unread > 0) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().clickable { onOpen(summary.id) }.semantics { contentDescription = description }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val other = summary.other
            if (summary.conversation.kind == ConversationKind.Direct && other != null) {
                com.cirava.app.core.design.component.PersonAvatar(name = title, key = other.value)
            } else {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(44.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(com.cirava.app.core.design.CiravaIcons.Group, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }
            Spacer(Modifier.width(CiravaSpacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (summary.unread > 0) FontWeight.SemiBold else FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (flags.isNotEmpty()) {
                        Spacer(Modifier.width(CiravaSpacing.sm))
                        Text(flags.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(preview, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Spacer(Modifier.width(CiravaSpacing.md))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    summary.lastMessage?.let { MessagingCopy.relative(it.createdAt, now).resolve() } ?: MessagingCopy.relative(summary.conversation.createdAt, now).resolve(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (summary.unread > 0) {
                    Spacer(Modifier.height(4.dp))
                    Surface(color = MaterialTheme.colorScheme.primary, shape = MaterialTheme.shapes.small) {
                        Text(
                            summary.unread.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}
