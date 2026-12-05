package com.cirava.app.features.safety

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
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
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is SafetyMessage.Success -> m.text; is SafetyMessage.Failure -> m.text }.resolve(context))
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
            TextButton(onClick = onBack) { Text(stringResource(R.string.emergency_contacts_safety_settings)) }
            Text(stringResource(R.string.emergency_contacts_emergency_contacts), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.emergency_contacts_people_cirava_tries_when_you_ask_for_hel),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when (state) {
                EmergencyContactsState.NoBackend -> Text(
                    stringResource(R.string.emergency_contacts_this_build_isn_t_connected_to_cirava_s_s),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                EmergencyContactsState.Loading -> Text(stringResource(R.string.emergency_contacts_loading), style = MaterialTheme.typography.bodyMedium)
                EmergencyContactsState.Unreachable -> {
                    Text(
                        stringResource(R.string.emergency_contacts_cirava_can_t_be_reached_right_now_so_you),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.emergency_contacts_try_again)) }
                }
                is EmergencyContactsState.Content -> {
                    if (state.stale) {
                        Text(stringResource(R.string.emergency_contacts_couldn_t_refresh_this_is_what_cirava_las), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Text(
                        // Since R9 contacts who use Cirava are told in the app; since 5 Dec 2026 others with an
                        // address are emailed. The line names only the channels this deployment really has.
                        deliveryHeader(state.smsAvailable, state.emailAvailable).resolve(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // First on the screen, because a notification about one lands here (R9).
                    if (state.alertsForMe.isNotEmpty()) {
                        Text(stringResource(R.string.emergency_contacts_people_who_listed_you), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        state.alertsForMe.forEach { row -> ContactAlertCard(row) }
                    }

                    if (state.requests.isNotEmpty()) {
                        Text(stringResource(R.string.emergency_contacts_asked_to_be_your_contact), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        state.requests.forEach { row ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                    Text(stringResource(R.string.emergency_contacts_listed_you, row.askedBy.resolve()), style = MaterialTheme.typography.bodyLarge)
                                    Text(stringResource(R.string.emergency_contacts_if_you_agree_you_may_be_told_when_they_a), style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                        Button(onClick = { onAnswer(row, true) }) { Text(stringResource(R.string.emergency_contacts_agree)) }
                                        OutlinedButton(onClick = { onAnswer(row, false) }) { Text(stringResource(R.string.emergency_contacts_decline)) }
                                    }
                                }
                            }
                        }
                    }

                    Text(stringResource(R.string.emergency_contacts_your_contacts), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    if (state.contacts.isEmpty()) {
                        Text(stringResource(R.string.emergency_contacts_you_haven_t_added_anyone_yet), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            smsAvailable = state.smsAvailable,
                            emailAvailable = state.emailAvailable,
                            emailStopped = contact.id in state.emailStopped
                        )
                    }
                    if (state.contacts.size < EmergencyContact.MAX_CONTACTS) {
                        Button(onClick = { draft = Draft(null, "", "", "", null) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.emergency_contacts_add_a_contact)) }
                    }

                    draft?.let { d ->
                        ContactEditor(
                            draft = d,
                            linkable = state.linkable,
                            emailAvailable = state.emailAvailable,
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
            title = { Text(stringResource(R.string.emergency_contacts_remove_title, contact.displayName)) },
            text = { Text(stringResource(R.string.emergency_contacts_they_won_t_be_told_about_future_alerts)) },
            confirmButton = { TextButton(onClick = { onRemove(contact); removing = null }) { Text(stringResource(R.string.emergency_contacts_remove)) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.emergency_contacts_keep)) } }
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
    smsAvailable: Boolean,
    emailAvailable: Boolean = false,
    emailStopped: Boolean = false
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text("$position. ${contact.displayName}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            val channels = listOfNotNull(contact.phone, contact.email, contact.account?.let { stringResource(R.string.emergency_contacts_uses_cirava) })
            Text(channels.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(verificationLine(contact, smsAvailable, emailAvailable, emailStopped).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                TextButton(onClick = { onMove(-1) }, enabled = !isFirst) { Text(stringResource(R.string.emergency_contacts_up)) }
                TextButton(onClick = { onMove(1) }, enabled = !isLast) { Text(stringResource(R.string.emergency_contacts_down)) }
                TextButton(onClick = onEdit) { Text(stringResource(R.string.emergency_contacts_edit)) }
                TextButton(onClick = onRemove) { Text(stringResource(R.string.emergency_contacts_remove)) }
            }
            if (contact.account != null && contact.verification != EmergencyContactVerification.Verified && contact.verification != EmergencyContactVerification.Pending) {
                OutlinedButton(onClick = onAskToConfirm) { Text(stringResource(R.string.emergency_contacts_ask_them_to_confirm)) }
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
    val time = java.time.format.DateTimeFormatter.ofPattern(stringResource(R.string.emergency_contacts_d_mmm_hh_mm)).withZone(java.time.ZoneId.systemDefault()).format(a.createdAt)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(
                if (a.resolved) stringResource(R.string.emergency_contacts_alert_resolved, row.from.resolve()) else when (a.reason) {
                    SafetyAlertReason.MissedCheckIn -> stringResource(R.string.emergency_contacts_alert_missed, row.from.resolve())
                    SafetyAlertReason.HelpRequested -> stringResource(R.string.emergency_contacts_alert_help, row.from.resolve())
                    SafetyAlertReason.RouteDeviation -> stringResource(R.string.emergency_contacts_alert_off_route, row.from.resolve())
                },
                style = MaterialTheme.typography.bodyLarge,
                color = if (a.resolved) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
            )
            Text(
                if (a.resolved) stringResource(R.string.emergency_contacts_alert_from_time, time) else stringResource(R.string.emergency_contacts_alert_at_time, time),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** What reaches contacts who do not use Cirava, naming only channels this deployment has. */
internal fun deliveryHeader(smsAvailable: Boolean, emailAvailable: Boolean): UiText = when {
    smsAvailable && emailAvailable -> res(R.string.emergency_contacts_header_text_and_email)
    emailAvailable -> res(R.string.emergency_contacts_header_email_only)
    smsAvailable -> res(R.string.emergency_contacts_contacts_who_use_cirava_are_told_in_the_2)
    else -> res(R.string.emergency_contacts_contacts_who_use_cirava_are_told_in_the)
}

/** Never says a contact agreed unless they did: "we will try" and "they agreed" are different promises. */
internal fun verificationLine(
    contact: EmergencyContact,
    smsAvailable: Boolean,
    emailAvailable: Boolean = false,
    emailStopped: Boolean = false
): UiText = when (contact.verification) {
    EmergencyContactVerification.Unverified ->
        if (contact.account == null) {
            // The same order the server tries: a text first, an email when there is no text to send.
            val texted = smsAvailable && contact.phone != null
            val emailable = emailAvailable && contact.email != null
            when {
                texted -> res(R.string.emergency_contacts_verification_not_asked_texted)
                emailable && emailStopped -> res(R.string.emergency_contacts_verification_email_stopped)
                emailable -> res(R.string.emergency_contacts_verification_not_asked_emailed)
                // Reachable now if the person adds the one thing this deployment can use.
                emailAvailable && contact.email == null -> res(R.string.emergency_contacts_verification_add_an_email)
                else -> res(R.string.emergency_contacts_verification_not_asked_no_texting)
            }
        }
        else res(R.string.emergency_contacts_verification_not_asked)
    EmergencyContactVerification.Pending -> res(R.string.emergency_contacts_verification_pending)
    EmergencyContactVerification.Verified -> res(R.string.emergency_contacts_verification_verified)
    EmergencyContactVerification.Declined -> res(R.string.emergency_contacts_verification_declined)
}

@Composable
private fun ContactEditor(
    draft: Draft,
    linkable: List<LinkableMember>,
    onChange: (Draft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    emailAvailable: Boolean = false
) {
    val nameOk = draft.name.isNotBlank() && draft.name.trim().length <= EmergencyContact.MAX_NAME
    val phoneOk = draft.phone.isBlank() || draft.phone.trim().length in 3..EmergencyContact.MAX_PHONE
    val emailOk = draft.email.isBlank() || (draft.email.trim().length in 3..EmergencyContact.MAX_EMAIL && '@' in draft.email)
    val reachable = draft.phone.isNotBlank() || draft.email.isNotBlank() || draft.link != null || draft.editing?.account != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (draft.editing == null) stringResource(R.string.emergency_contacts_add_an_emergency_contact) else stringResource(R.string.emergency_contacts_edit_title, draft.editing.displayName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = draft.name, onValueChange = { onChange(draft.copy(name = it)) }, label = { Text(stringResource(R.string.emergency_contacts_name)) }, singleLine = true, isError = !nameOk && draft.name.isNotEmpty())
                OutlinedTextField(
                    value = draft.phone, onValueChange = { onChange(draft.copy(phone = it)) }, label = { Text(stringResource(R.string.emergency_contacts_phone_optional)) }, singleLine = true,
                    isError = !phoneOk, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
                )
                OutlinedTextField(
                    value = draft.email, onValueChange = { onChange(draft.copy(email = it)) }, label = { Text(stringResource(R.string.emergency_contacts_email_optional)) }, singleLine = true,
                    isError = !emailOk, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    // Said before saving, not after: adding an address sends that person a note (5 Dec 2026).
                    supportingText = if (emailAvailable && draft.email.isNotBlank() && draft.link == null && draft.editing?.account == null) {
                        { Text(stringResource(R.string.emergency_contacts_email_notice_hint)) }
                    } else null
                )
                if (draft.editing == null && linkable.isNotEmpty()) {
                    Text(stringResource(R.string.emergency_contacts_do_they_use_cirava_link_them_so_they_can), style = MaterialTheme.typography.bodySmall)
                    FilterChip(selected = draft.link == null, onClick = { onChange(draft.copy(link = null)) }, label = { Text(stringResource(R.string.emergency_contacts_not_linked)) })
                    linkable.forEach { m ->
                        FilterChip(selected = draft.link == m.account, onClick = { onChange(draft.copy(link = m.account)) }, label = { Text(m.label) })
                    }
                }
                if (!reachable) Text(stringResource(R.string.emergency_contacts_add_a_phone_an_email_or_link_them_so_the), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onSave, enabled = nameOk && phoneOk && emailOk && reachable) { Text(stringResource(R.string.emergency_contacts_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.emergency_contacts_cancel)) } }
    )
}
