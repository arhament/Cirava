package com.cirava.app.features.messaging

import androidx.compose.ui.platform.testTag
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.ReactionPolicy
import com.cirava.app.domain.messaging.service.ConversationView
import kotlinx.coroutines.delay
import java.time.Instant

/**
 * One conversation: grouped by day, the sender named where it matters, an honest state
 * under every message of mine, an unread line, and a composer that never claims more
 * than this phone knows (docs/adr/0030).
 */
@Composable
fun ConversationDetailScreen(
    host: MessagingHost,
    conversationId: ConversationId,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Places a call in a direct conversation (docs/adr/0050); null where this build has no calls. */
    onCall: ((video: Boolean) -> Unit)? = null
) {
    val state by host.detail.collectAsStateWithLifecycle()
    com.cirava.app.features.trust.RefreshPeopleOnOpen(conversationId)
    LifecycleStartEffect(host, conversationId) {
        host.screenStarted()
        host.select(conversationId)
        onStopOrDispose {
            host.screenStopped()
            host.select(null)
        }
    }
    ConversationDetailContent(
        state = state,
        conversationId = conversationId,
        onBack = onBack,
        onOpenSettings = onOpenSettings,
        onSend = { host.send(conversationId, it) },
        onDraft = { host.saveDraft(conversationId, it) },
        onRead = { host.markRead(conversationId, it) },
        onRetry = { host.retry(conversationId, it) },
        onEdit = { id, text -> host.edit(conversationId, id, text) },
        onDeleteForMe = { host.deleteForMe(conversationId, it) },
        onDeleteForEveryone = { host.deleteForEveryone(conversationId, it) },
        onReact = { id, emoji -> host.react(conversationId, id, emoji) },
        modifier = modifier,
        onCall = onCall
    )
}

@Composable
fun ConversationDetailContent(
    state: ConversationDetailState,
    conversationId: ConversationId,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onSend: (String) -> Unit,
    onDraft: (String) -> Unit,
    onRead: (Long) -> Unit,
    onRetry: (MessageId) -> Unit,
    onEdit: (MessageId, String) -> Unit,
    onDeleteForMe: (MessageId) -> Unit,
    onDeleteForEveryone: (MessageId) -> Unit,
    onReact: (MessageId, String?) -> Unit,
    modifier: Modifier = Modifier,
    onCall: ((video: Boolean) -> Unit)? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding()) {
            when (state) {
                ConversationDetailState.Loading -> Header(stringResource(R.string.conversation_detail_conversation), onBack, null)
                ConversationDetailState.Unavailable -> {
                    Header(stringResource(R.string.conversation_detail_conversation), onBack, null)
                    ErrorState(title = MessagingCopy.UNAVAILABLE_TITLE.resolve(), description = MessagingCopy.UNAVAILABLE_BODY.resolve())
                }
                is ConversationDetailState.Content -> {
                    val view = state.view
                    Header(MessagingCopy.title(view.summary, state.me, view.labels).resolve(), onBack, onOpenSettings)
                    if (onCall != null && view.summary.conversation.kind == ConversationKind.Direct && view.summary.conversation.isActive) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg),
                            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
                        ) {
                            OutlinedButton(onClick = { onCall(false) }) { Text(stringResource(R.string.conversation_detail_call)) }
                            OutlinedButton(onClick = { onCall(true) }) { Text(stringResource(R.string.conversation_detail_video_call)) }
                        }
                    }
                    MessageList(state.me, view, onRead, onRetry, onEdit, onDeleteForMe, onDeleteForEveryone, onReact, Modifier.weight(1f))
                    val blocks = com.cirava.app.features.trust.rememberBlockDirectory()
                    val blockedIds = blocks?.blocked?.collectAsStateWithLifecycle()?.value.orEmpty().map { it.account }.toSet()
                    val partner = view.participants.firstOrNull { it.accountId != state.me }?.accountId
                    val blockedPartner = view.summary.conversation.kind == com.cirava.app.domain.messaging.ConversationKind.Direct && partner != null && partner in blockedIds
                    if (blockedPartner && partner != null) {
                        // You blocked them (2026-11-29): no composer, and the way back is offered, not hidden.
                        var unblocking by remember { mutableStateOf(false) }
                        val partnerName = MessagingCopy.person(partner, state.me, view.labels).resolve()
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm).testTag("conversation.blocked")) {
                            Text(stringResource(R.string.conversation_blocked_notice, partnerName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            TextButton(onClick = { unblocking = true }) { Text(stringResource(R.string.unblock_action)) }
                        }
                        if (unblocking) com.cirava.app.features.trust.UnblockDialog(partner, partnerName, onDismiss = { unblocking = false }, directory = blocks)
                    } else {
                        Composer(conversationId, view, onSend, onDraft)
                    }
                }
            }
        }
    }
}

@Composable
private fun Header(title: String, onBack: () -> Unit, onOpenSettings: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        com.cirava.app.core.design.component.BackLink(stringResource(R.string.conversation_detail_messages), onClick = onBack)
        Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, modifier = Modifier.weight(1f, fill = false).padding(horizontal = CiravaSpacing.sm))
        if (onOpenSettings != null) TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.conversation_detail_details)) } else Spacer(Modifier.width(72.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageList(
    me: AccountId,
    view: ConversationView,
    onRead: (Long) -> Unit,
    onRetry: (MessageId) -> Unit,
    onEdit: (MessageId, String) -> Unit,
    onDeleteForMe: (MessageId) -> Unit,
    onDeleteForEveryone: (MessageId) -> Unit,
    onReact: (MessageId, String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val messages = view.messages
    val listState = rememberLazyListState()
    // The unread line marks where reading started this visit; marking read must not pull it out from under the reader.
    val unreadAnchor = remember(view.summary.id) { view.firstUnreadSequence }
    // What is on screen is read: the cursor follows the newest visible message, never a hidden one.
    val totalItems = messages.size + messages.map { MessagingCopy.dayOf(it.createdAt) }.distinct().size +
        (if (unreadAnchor != null) 1 else 0) + (if (view.summary.conversation.isActive) 0 else 1)
    LaunchedEffect(messages.lastOrNull()?.localSequence) {
        messages.lastOrNull()?.let { onRead(it.localSequence) }
        if (totalItems > 0) listState.scrollToItem(totalItems - 1)
    }
    var actions by remember { mutableStateOf<Message?>(null) }
    if (messages.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth()) {
            EmptyState(title = MessagingCopy.EMPTY_DETAIL.resolve(), description = MessagingCopy.PRIVATE_LIMITATION.resolve())
        }
        return
    }
    val direct = view.summary.conversation.kind == ConversationKind.Direct
    LazyColumn(state = listState, modifier = modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = CiravaSpacing.sm)) {
        var previous: Message? = null
        messages.forEach { message ->
            val newDay = previous == null || MessagingCopy.dayOf(previous!!.createdAt) != MessagingCopy.dayOf(message.createdAt)
            if (newDay) {
                item(key = "day-${message.localSequence}") { DayLabel(MessagingCopy.day(message.createdAt, view.now).resolve()) }
            }
            if (unreadAnchor != null && message.localSequence == unreadAnchor) {
                item(key = "unread") { UnreadLine() }
            }
            val showSender = !direct && message.senderId != me && (previous == null || previous!!.senderId != message.senderId || newDay)
            item(key = message.id.value) {
                MessageRow(message, me, view.labels, showSender, view.receipts.any { it.accountId != me && it.upToSequence >= message.localSequence && message.senderId == me }) { actions = message }
            }
            previous = message
        }
        if (!view.summary.conversation.isActive) {
            item(key = "closed") {
                Text(MessagingCopy.CLOSED.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(CiravaSpacing.lg))
            }
        }
    }
    var reporting by remember { mutableStateOf<Message?>(null) }
    reporting?.let { message ->
        val sender = MessagingCopy.person(message.senderId, me, view.labels).resolve()
        com.cirava.app.features.trust.ReportSheet(
            subject = com.cirava.app.features.trust.ReportSubject.Message(message.senderId, sender, message.conversationId.value, message.id.value, message.body),
            onDismiss = { reporting = null }
        )
    }
    actions?.let { message ->
        MessageActionsDialog(
            message = message, me = me, canSend = view.canSend,
            onDismiss = { actions = null },
            // Someone else's message that still says something (2026-11-29).
            onReport = if (message.senderId != me && !message.isDeleted) ({ reporting = message; actions = null }) else null,
            onRetry = { onRetry(message.id); actions = null },
            onEdit = { text -> onEdit(message.id, text); actions = null },
            onDeleteForMe = { onDeleteForMe(message.id); actions = null },
            onDeleteForEveryone = { onDeleteForEveryone(message.id); actions = null },
            onReact = { emoji -> onReact(message.id, emoji); actions = null }
        )
    }
}

@Composable
private fun DayLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.sm), textAlign = androidx.compose.ui.text.style.TextAlign.Center
    )
}

@Composable
private fun UnreadLine() {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
        Text(MessagingCopy.NEW_MESSAGES.resolve(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = CiravaSpacing.sm))
        HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(message: Message, me: AccountId, labels: Map<AccountId, PersonLabel>, showSender: Boolean, readByOther: Boolean, onLongPress: () -> Unit) {
    val mine = message.senderId == me
    val stateLine = buildList {
        add(MessagingCopy.time(message.createdAt))
        if (message.editedAt != null && !message.isDeleted) add(MessagingCopy.EDITED.resolve())
        if (mine && !message.isDeleted) MessagingCopy.delivery(message)?.resolve()?.let { add(it) }
        if (mine && readByOther) add(stringResource(R.string.conversation_detail_read))
    }.joinToString(" · ")
    val body = if (message.isDeleted) MessagingCopy.DELETED.resolve() else message.body
    val description = buildString {
        append(if (mine) stringResource(R.string.conversation_detail_you) else MessagingCopy.person(message.senderId, me, labels).resolve()); append(": "); append(body); append(". "); append(stateLine)
        if (message.reactions.isNotEmpty()) { append(stringResource(R.string.conversation_detail_reactions)); append(message.reactions.joinToString(" ") { it.emoji }) }
    }
    val failed = message.delivery is DeliveryState.Failed
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = 3.dp),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start
    ) {
        if (showSender) {
            Text(MessagingCopy.person(message.senderId, me, labels).resolve(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 2.dp))
        }
        Surface(
            color = when {
                failed -> MaterialTheme.colorScheme.errorContainer
                mine -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
            shape = MaterialTheme.shapes.large,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .combinedClickable(onClick = {}, onLongClick = onLongPress)
                .semantics { contentDescription = description }
        ) {
            Column(modifier = Modifier.padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.sm)) {
                Text(
                    body,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (message.isDeleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (message.isDeleted) FontWeight.Light else FontWeight.Normal
                )
                Text(stateLine, style = MaterialTheme.typography.labelSmall, color = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            }
        }
        if (message.reactions.isNotEmpty()) {
            Text(
                message.reactions.groupBy { it.emoji }.entries.joinToString("  ") { (emoji, who) -> if (who.size > 1) "$emoji ${who.size}" else emoji },
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun MessageActionsDialog(
    message: Message, me: AccountId, canSend: Boolean,
    onDismiss: () -> Unit, onRetry: () -> Unit, onEdit: (String) -> Unit,
    onDeleteForMe: () -> Unit, onDeleteForEveryone: () -> Unit, onReact: (String?) -> Unit,
    onReport: (() -> Unit)? = null
) {
    val mine = message.senderId == me
    var editing by rememberSaveable { mutableStateOf(false) }
    var editText by rememberSaveable { mutableStateOf(message.body) }
    val myReaction = message.reactions.firstOrNull { it.accountId == me }?.emoji
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) stringResource(R.string.conversation_detail_edit_message) else stringResource(R.string.conversation_detail_message)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                if (editing) {
                    OutlinedTextField(value = editText, onValueChange = { editText = it }, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 6, label = { Text(stringResource(R.string.conversation_detail_message)) })
                } else {
                    if (!message.isDeleted && canSend) {
                        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                            ReactionPolicy.ALLOWED.forEach { emoji ->
                                val reactionDescription = if (myReaction == emoji) stringResource(R.string.conversation_detail_remove_reaction, emoji) else stringResource(R.string.conversation_detail_react, emoji)
                                TextButton(onClick = { onReact(if (myReaction == emoji) null else emoji) }, modifier = Modifier.semantics { contentDescription = reactionDescription }) {
                                    Text(emoji, style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                    if (mine && message.delivery is DeliveryState.Failed) TextButton(onClick = onRetry) { Text(stringResource(R.string.conversation_detail_retry_sending)) }
                    if (mine && !message.isDeleted && canSend) TextButton(onClick = { editing = true }) { Text(stringResource(R.string.conversation_detail_edit)) }
                    TextButton(onClick = onDeleteForMe) { Text(stringResource(R.string.conversation_detail_delete_for_me)) }
                    if (mine && !message.isDeleted) TextButton(onClick = onDeleteForEveryone) { Text(stringResource(R.string.conversation_detail_delete_for_everyone)) }
                    onReport?.let { TextButton(onClick = it, modifier = Modifier.testTag("message.report")) { Text(stringResource(R.string.report_message_action), color = MaterialTheme.colorScheme.error) } }
                }
            }
        },
        confirmButton = {
            if (editing) TextButton(onClick = { onEdit(editText) }, enabled = editText.isNotBlank()) { Text(stringResource(R.string.conversation_detail_save)) }
            else TextButton(onClick = onDismiss) { Text(stringResource(R.string.conversation_detail_close)) }
        },
        dismissButton = { if (editing) TextButton(onClick = { editing = false }) { Text(stringResource(R.string.conversation_detail_cancel)) } }
    )
}

/**
 * Text only. The draft is kept locally while typing (debounced) and cleared by a send;
 * the send control is disabled when there is nothing to send or nowhere to send it.
 */
@Composable
private fun Composer(conversationId: ConversationId, view: ConversationView, onSend: (String) -> Unit, onDraft: (String) -> Unit) {
    var text by rememberSaveable(conversationId.value) { mutableStateOf(view.summary.draft?.text ?: "") }
    var lastSaved by remember { mutableStateOf(view.summary.draft?.text ?: "") }
    LaunchedEffect(text) {
        if (text == lastSaved) return@LaunchedEffect
        delay(DRAFT_DEBOUNCE_MILLIS)
        lastSaved = text
        onDraft(text)
    }
    val length = text.codePointCount(0, text.length)
    val max = MessagePolicy.DEFAULT_MAX_LENGTH
    val canSend = view.canSend && text.isNotBlank() && length <= max
    val messageFieldDescription = stringResource(R.string.conversation_detail_message)
    val sendDescription = stringResource(R.string.conversation_detail_send_message)
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)) {
        if (!view.canSend) {
            Text(
                if (!view.summary.conversation.isActive) MessagingCopy.CLOSED.resolve() else stringResource(R.string.conversation_detail_you_can_t_send_here_any_more),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = CiravaSpacing.xs)
            )
        }
        Row(verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f).semantics { contentDescription = messageFieldDescription },
                placeholder = { Text(stringResource(R.string.conversation_detail_message)) },
                enabled = view.canSend,
                maxLines = 5,
                supportingText = if (length > max - 200) { { Text("$length / $max") } } else null
            )
            Spacer(Modifier.width(CiravaSpacing.sm))
            Button(
                onClick = { val out = text; text = ""; lastSaved = ""; onSend(out) },
                enabled = canSend,
                modifier = Modifier.height(56.dp).semantics { contentDescription = sendDescription }
            ) { Text(stringResource(R.string.conversation_detail_send)) }
        }
    }
}

private const val DRAFT_DEBOUNCE_MILLIS = 400L
