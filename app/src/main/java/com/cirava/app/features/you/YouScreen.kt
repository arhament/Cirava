package com.cirava.app.features.you

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.cirava.app.R
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.ListCard
import com.cirava.app.core.design.component.ListRow
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.core.design.component.ScreenHeader
import com.cirava.app.core.design.component.SectionHeader
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.launch

/** Where the "You" hub's rows lead. A null entry is a feature this build does not have: no row. */
data class YouDestinations(
    val location: () -> Unit,
    val safetySettings: () -> Unit,
    val notifications: () -> Unit,
    val account: () -> Unit,
    val driving: () -> Unit,
    val emergencyContacts: (() -> Unit)? = null,
    val automations: (() -> Unit)? = null,
    val privacy: (() -> Unit)? = null,
    val membership: (() -> Unit)? = null,
    /** People this person blocked (2026-11-29). */
    val blocked: (() -> Unit)? = null
)

/**
 * Everything about *you*, as one calm settings list: what you share, how you are kept safe,
 * what Cirava keeps, and your account. Every row says where it goes in words; nothing is a
 * bare icon. Membership sits here, below nothing safety-related — paying never changes
 * whether a check-in or a call for help reaches anyone.
 */
@Composable
fun YouScreen(
    accountLine: String?,
    accountKey: String,
    versionName: String,
    go: YouDestinations,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    /** One short word for the membership row ("Free", "Plus"); null shows none. */
    membershipBadge: String? = null,
    drivingBadge: String? = null,
    /** The name this person chose (docs/adr/0053); null when they have none. */
    displayName: String? = null,
    /** Saves a new name (null removes it). Null when this build cannot store names. */
    onSaveName: ((String?) -> Unit)? = null,
    /** This person has a photo now (2026-11-29). */
    hasPhoto: Boolean = false,
    /** Uploads a prepared JPEG (null: the picture could not be read). Null when this build cannot store photos. */
    onSavePhoto: ((ByteArray?) -> Unit)? = null,
    onRemovePhoto: (() -> Unit)? = null
) {
    var editingName by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    var choosingPhoto by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val photoScope = androidx.compose.runtime.rememberCoroutineScope()
    // Android's photo picker: Cirava sees only the one picture chosen, and asks for no storage permission.
    val pickPhoto = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && onSavePhoto != null) photoScope.launch {
            val prepared = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { com.cirava.app.data.people.PhotoPreparation.prepare(context, uri) }
            onSavePhoto(prepared)
        }
    }
    fun launchPicker() = pickPhoto.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
    if (choosingPhoto && onSavePhoto != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { choosingPhoto = false },
            title = { Text(stringResource(R.string.you_photo)) },
            text = { Text(stringResource(R.string.you_photo_set)) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { choosingPhoto = false; launchPicker() }, modifier = Modifier.testTag("you.photo.choose")) { Text(stringResource(R.string.you_photo_choose)) } },
            dismissButton = onRemovePhoto?.let { remove -> { androidx.compose.material3.TextButton(onClick = { choosingPhoto = false; remove() }, modifier = Modifier.testTag("you.photo.remove")) { Text(stringResource(R.string.you_photo_remove)) } } }
        )
    }
    if (editingName && onSaveName != null) {
        NameDialog(current = displayName, onSave = { onSaveName(it); editingName = false }, onDismiss = { editingName = false })
    }
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(start = CiravaSpacing.md, end = CiravaSpacing.md, bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            item { ScreenHeader(title = stringResource(R.string.you_title), inset = CiravaSpacing.sm) }
            item {
                Surface(
                    onClick = go.account,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().testTag("you.account")
                ) {
                    Row(
                        modifier = Modifier.padding(CiravaSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
                    ) {
                        PersonAvatar(name = displayName ?: accountLine ?: stringResource(R.string.you_title), key = accountKey)
                        Column(modifier = Modifier.weight(1f)) {
                            displayName?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                            Text(accountLine ?: stringResource(R.string.you_account_fallback), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                            Text(stringResource(R.string.you_account_line), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            onSaveName?.let {
                item {
                    ListCard(modifier = Modifier.padding(top = CiravaSpacing.sm)) {
                        ListRow(
                            stringResource(R.string.you_name),
                            icon = Icons.Filled.Person,
                            subtitle = displayName?.let { stringResource(R.string.you_name_set, it) }
                                ?: stringResource(R.string.you_name_unset),
                            onClick = { editingName = true },
                            modifier = Modifier.testTag("you.name")
                        )
                        if (onSavePhoto != null) ListRow(
                            stringResource(R.string.you_photo),
                            icon = Icons.Filled.Person,
                            subtitle = stringResource(if (hasPhoto) R.string.you_photo_set else R.string.you_photo_unset),
                            onClick = { if (hasPhoto) choosingPhoto = true else launchPicker() },
                            modifier = Modifier.testTag("you.photo")
                        )
                    }
                }
            }

            go.membership?.let { open ->
                item {
                    ListCard(modifier = Modifier.padding(top = CiravaSpacing.sm)) {
                        ListRow(
                            stringResource(R.string.you_membership),
                            icon = Icons.Filled.Star,
                            subtitle = stringResource(R.string.you_membership_line),
                            badge = membershipBadge,
                            tint = MaterialTheme.colorScheme.tertiary,
                            tileColor = MaterialTheme.colorScheme.tertiaryContainer,
                            onClick = open
                        )
                    }
                }
            }

            item { SectionHeader(stringResource(R.string.you_section_sharing), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                ListCard {
                    ListRow(stringResource(R.string.you_location), icon = Icons.Filled.LocationOn, subtitle = stringResource(R.string.you_location_line), onClick = go.location)
                    ListRow(stringResource(R.string.you_safety_settings), icon = CiravaIcons.Shield, subtitle = stringResource(R.string.you_safety_settings_line), onClick = go.safetySettings)
                    go.emergencyContacts?.let { ListRow(stringResource(R.string.you_emergency_contacts), icon = Icons.Filled.Call, subtitle = stringResource(R.string.you_emergency_contacts_line), onClick = it) }
                    ListRow(stringResource(R.string.you_driving), icon = CiravaIcons.Car, badge = drivingBadge, onClick = go.driving)
                    go.automations?.let { ListRow(stringResource(R.string.you_automations), icon = CiravaIcons.Bolt, subtitle = stringResource(R.string.you_automations_line), onClick = it, modifier = Modifier.testTag("you.automations")) }
                }
            }

            item { SectionHeader(stringResource(R.string.you_section_app), modifier = Modifier.padding(horizontal = CiravaSpacing.sm)) }
            item {
                ListCard {
                    ListRow(stringResource(R.string.you_notifications), icon = Icons.Filled.Notifications, onClick = go.notifications)
                    go.privacy?.let { ListRow(stringResource(R.string.you_privacy), icon = Icons.Filled.Lock, subtitle = stringResource(R.string.you_privacy_line), onClick = it) }
                    go.blocked?.let { ListRow(stringResource(R.string.you_blocked), icon = Icons.Filled.Person, subtitle = stringResource(R.string.you_blocked_line), onClick = it, modifier = Modifier.testTag("you.blocked")) }
                    ListRow(stringResource(R.string.you_account), icon = Icons.Filled.Settings, onClick = go.account)
                    ListRow(stringResource(R.string.you_about), icon = Icons.Filled.Info, subtitle = stringResource(R.string.you_version, versionName), showChevron = false)
                }
            }

            item {
                ListCard(modifier = Modifier.padding(top = CiravaSpacing.md)) {
                    ListRow(
                        stringResource(R.string.you_sign_out),
                        icon = Icons.AutoMirrored.Filled.ExitToApp,
                        tint = MaterialTheme.colorScheme.error,
                        tileColor = MaterialTheme.colorScheme.errorContainer,
                        showChevron = false,
                        onClick = onSignOut
                    )
                }
            }
        }
    }
}

/** Edits the display name, with the shared rule saying why a name can't be used before it is sent. */
@Composable
private fun NameDialog(current: String?, onSave: (String?) -> Unit, onDismiss: () -> Unit) {
    var text by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(current.orEmpty()) }
    val problem = runCatching { com.cirava.contract.v1.DisplayNames.normalize(text) }.exceptionOrNull()?.message
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.name_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Text(stringResource(R.string.name_dialog_body), style = MaterialTheme.typography.bodyMedium)
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.name_dialog_field)) },
                    singleLine = true,
                    isError = problem != null,
                    supportingText = { Text(problem ?: stringResource(R.string.name_dialog_count, text.trim().length, com.cirava.contract.v1.DisplayNames.MAX_LENGTH)) },
                    modifier = Modifier.testTag("you.name.field")
                )
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onSave(text) }, enabled = problem == null) { Text(stringResource(R.string.action_save)) } },
        dismissButton = {
            Row {
                if (current != null) androidx.compose.material3.TextButton(onClick = { onSave(null) }) { Text(stringResource(R.string.action_remove)) }
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
            }
        }
    )
}

@Preview(name = "You · light", showBackground = true, heightDp = 900)
@Composable
private fun YouPreview() {
    CiravaTheme {
        YouScreen(
            accountLine = "sana@example.com",
            accountKey = "acct_1",
            versionName = "1.0",
            go = YouDestinations({}, {}, {}, {}, {}, {}, {}, {}, {}),
            onSignOut = {},
            membershipBadge = stringResource(R.string.you_free)
        )
    }
}
