package com.cirava.app.features.safety

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.app.domain.safety.SafetyAlertReason

@Composable
fun EmergencyContactsScreen(onBack: () -> Unit, viewModel: EmergencyContactsViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    EmergencyContactsContent(
        state = state,
        message = message,
        onMessageShown = viewModel::clearMessage,
        onBack = onBack,
        onRetry = viewModel::refresh,
        onAdd = viewModel::add,
        onEdit = viewModel::edit,
        onRemove = viewModel::remove,
        onMove = viewModel::move,
        onAskToConfirm = viewModel::requestVerification,
        onAnswer = viewModel::answer,
        modifier = modifier
    )
}

/** The editor's working state: a new contact when [editing] is null. */
private data class Draft(val editing: EmergencyContact?, val name: String, val phone: String, val email: String, val link: AccountId?)

@Composable
fun EmergencyContactsContent(
    state: EmergencyContactsState,
    message: SafetyMessage?,
    onMessageShown: () -> Unit,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onAdd: (String, String?, String?, AccountId?) -> Unit,
    onEdit: (EmergencyContact, String, String?, String?) -> Unit,
    onRemove: (EmergencyContact) -> Unit,
    onMove: (EmergencyContact, Int) -> Unit,
    onAskToConfirm: (EmergencyContact) -> Unit,
    onAnswer: (RequestRow, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is SafetyMessage.Success -> m.text; is SafetyMessage.Failure -> m.text })
        onMessageShown()
    }
    var draft by remember { mutableStateOf<Draft?>(null) }
    var removing by remember { mutableStateOf<EmergencyContact?>(null) }

    Scaffold(modifier = modifier.fillMaxSize(), snackbarHost = { SnackbarHost(snackbar) }) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            TextButton(onClick = onBack) { Text("Safety settings") }
            Text("Emergency contacts", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "People Cirava tries when you ask for help, in the order you choose — as well as your circle. " +
                    "Cirava does not contact emergency services. In an emergency, call your local emergency number.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when (state) {
                EmergencyContactsState.NoBackend -> Text(
                    "This build isn't connected to Cirava's servers, so there are no emergency contacts to manage. Contacts are reached by the server, so a list kept only on this phone would reach nobody.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                EmergencyContactsState.Loading -> Text("Loading…", style = MaterialTheme.typography.bodyMedium)
                EmergencyContactsState.Unreachable -> {
                    Text(
                        "Cirava can't be reached right now, so your contacts can't be shown. This doesn't mean you have none.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedButton(onClick = onRetry) { Text("Try again") }
                }
                is EmergencyContactsState.Content -> {
                    if (state.stale) {
                        Text("Couldn't refresh. This is what Cirava last said.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        if (state.smsAvailable) "Contacts who use Cirava are told in the app; others with a phone number are sent a text. We can tell you it was sent, not that it was read."
                        // It said contacts who use Cirava "can still be reached in the app" -- nothing reaches
                        // them yet (recovery audit R9), so the screen must not promise it.
                        // Since R9 a contact who uses Cirava is reached in the app, so "doesn't reach your
                        // contacts" stopped being true; only contacts reachable solely by text or email wait.
                        else "Contacts who use Cirava are told in the app. This deployment can't send texts yet, so contacts who don't use Cirava aren't reached until texting is set up.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // First on the screen, because a notification about one lands here (R9).
                    if (state.alertsForMe.isNotEmpty()) {
                        Text("People who listed you", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        state.alertsForMe.forEach { row -> ContactAlertCard(row) }
                    }

                    if (state.requests.isNotEmpty()) {
                        Text("Asked to be your contact", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        state.requests.forEach { row ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                    Text("${row.askedBy} listed you as an emergency contact.", style = MaterialTheme.typography.bodyLarge)
                                    Text("If you agree, you may be told when they ask for help or miss a check-in.", style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                        Button(onClick = { onAnswer(row, true) }) { Text("Agree") }
                                        OutlinedButton(onClick = { onAnswer(row, false) }) { Text("Decline") }
                                    }
                                }
                            }
                        }
                    }

                    Text("Your contacts", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    if (state.contacts.isEmpty()) {
                        Text("You haven't added anyone yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    state.contacts.forEachIndexed { index, contact ->
                        ContactCard(
                            contact = contact,
                            position = index + 1,
                            isFirst = index == 0,
                            isLast = index == state.contacts.lastIndex,
                            onEdit = { draft = Draft(contact, contact.displayName, contact.phone.orEmpty(), contact.email.orEmpty(), contact.account) },
                            onRemove = { removing = contact },
                            onMove = { by -> onMove(contact, by) },
                            onAskToConfirm = { onAskToConfirm(contact) },
                            smsAvailable = state.smsAvailable
                        )
                    }
                    if (state.contacts.size < EmergencyContact.MAX_CONTACTS) {
                        Button(onClick = { draft = Draft(null, "", "", "", null) }, modifier = Modifier.fillMaxWidth()) { Text("Add a contact") }
                    }

                    draft?.let { d ->
                        ContactEditor(
                            draft = d,
                            linkable = state.linkable,
                            onChange = { draft = it },
                            onDismiss = { draft = null },
                            onSave = {
                                val editing = d.editing
                                if (editing == null) onAdd(d.name, d.phone, d.email, d.link) else onEdit(editing, d.name, d.phone, d.email)
                                draft = null
                            }
                        )
                    }
                }
            }
        }
    }

    removing?.let { contact ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${contact.displayName}?") },
            text = { Text("They won't be told about future alerts.") },
            confirmButton = { TextButton(onClick = { onRemove(contact); removing = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Keep") } }
        )
    }
}

@Composable
private fun ContactCard(
    contact: EmergencyContact,
    position: Int,
    isFirst: Boolean,
    isLast: Boolean,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    onMove: (Int) -> Unit,
    onAskToConfirm: () -> Unit,
    smsAvailable: Boolean
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text("$position. ${contact.displayName}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            val channels = listOfNotNull(contact.phone, contact.email, contact.account?.let { "uses Cirava" })
            Text(channels.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(verificationLine(contact, smsAvailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                TextButton(onClick = { onMove(-1) }, enabled = !isFirst) { Text("Up") }
                TextButton(onClick = { onMove(1) }, enabled = !isLast) { Text("Down") }
                TextButton(onClick = onEdit) { Text("Edit") }
                TextButton(onClick = onRemove) { Text("Remove") }
            }
            if (contact.account != null && contact.verification != EmergencyContactVerification.Verified && contact.verification != EmergencyContactVerification.Pending) {
                OutlinedButton(onClick = onAskToConfirm) { Text("Ask them to confirm") }
            }
        }
    }
}

/**
 * An alert that reached this person as somebody's contact. Says what happened and when, and that
 * nobody else is implied to have acted: Cirava does not know whether anyone has reached them.
 */
@Composable
private fun ContactAlertCard(row: ContactAlertRow) {
    val a = row.alert
    val time = java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(java.time.ZoneId.systemDefault()).format(a.createdAt)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(
                if (a.resolved) "${row.from} is okay — they resolved it." else when (a.reason) {
                    SafetyAlertReason.MissedCheckIn -> "${row.from} didn't confirm they were okay."
                    SafetyAlertReason.HelpRequested -> "${row.from} asked for help."
                    SafetyAlertReason.RouteDeviation -> "${row.from} went well off their route. They may be fine."
                },
                style = MaterialTheme.typography.bodyLarge,
                color = if (a.resolved) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
            )
            Text(
                if (a.resolved) "From $time." else "At $time. They listed you as an emergency contact. Try to reach them — Cirava hasn't contacted emergency services.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Never says a contact agreed unless they did: "we will try" and "they agreed" are different promises. */
internal fun verificationLine(contact: EmergencyContact, smsAvailable: Boolean): String = when (contact.verification) {
    EmergencyContactVerification.Unverified ->
        if (contact.account == null) {
            if (smsAvailable && contact.phone != null) "Not asked — they don't use Cirava. Texted when you ask for help or miss a check-in."
            else "Not asked — they don't use Cirava. Not reached until texting is set up."
        }
        else "Not asked to confirm yet."
    EmergencyContactVerification.Pending -> "Asked to confirm — waiting for their answer."
    EmergencyContactVerification.Verified -> "Agreed to be your contact."
    EmergencyContactVerification.Declined -> "Declined. Never told about missed check-ins."
}

@Composable
private fun ContactEditor(
    draft: Draft,
    linkable: List<LinkableMember>,
    onChange: (Draft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit
) {
    val nameOk = draft.name.isNotBlank() && draft.name.trim().length <= EmergencyContact.MAX_NAME
    val phoneOk = draft.phone.isBlank() || draft.phone.trim().length in 3..EmergencyContact.MAX_PHONE
    val emailOk = draft.email.isBlank() || (draft.email.trim().length in 3..EmergencyContact.MAX_EMAIL && '@' in draft.email)
    val reachable = draft.phone.isNotBlank() || draft.email.isNotBlank() || draft.link != null || draft.editing?.account != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (draft.editing == null) "Add an emergency contact" else "Edit ${draft.editing.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = draft.name, onValueChange = { onChange(draft.copy(name = it)) }, label = { Text("Name") }, singleLine = true, isError = !nameOk && draft.name.isNotEmpty())
                OutlinedTextField(
                    value = draft.phone, onValueChange = { onChange(draft.copy(phone = it)) }, label = { Text("Phone (optional)") }, singleLine = true,
                    isError = !phoneOk, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
                )
                OutlinedTextField(
                    value = draft.email, onValueChange = { onChange(draft.copy(email = it)) }, label = { Text("Email (optional)") }, singleLine = true,
                    isError = !emailOk, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                )
                if (draft.editing == null && linkable.isNotEmpty()) {
                    Text("Do they use Cirava? Link them so they can confirm.", style = MaterialTheme.typography.bodySmall)
                    FilterChip(selected = draft.link == null, onClick = { onChange(draft.copy(link = null)) }, label = { Text("Not linked") })
                    linkable.forEach { m ->
                        FilterChip(selected = draft.link == m.account, onClick = { onChange(draft.copy(link = m.account)) }, label = { Text(m.label) })
                    }
                }
                if (!reachable) Text("Add a phone, an email, or link them, so they can be reached.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onSave, enabled = nameOk && phoneOk && emailOk && reachable) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
