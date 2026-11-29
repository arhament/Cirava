package com.cirava.app.features.trust

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.cirava.app.R
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.data.trust.BlockDirectory
import com.cirava.app.data.trust.BlockOutcome
import com.cirava.app.domain.identity.AccountId
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

@Composable
fun rememberBlockDirectory(): BlockDirectory? {
    val context = LocalContext.current
    return remember { runCatching { EntryPointAccessors.fromApplication(context.applicationContext, ReportingEntryPoint::class.java).blockDirectory() }.getOrNull() }
}

/**
 * Re-reads names and photos when a screen about a person opens (finding P-1, 29 Nov 2026): a photo the server no
 * longer shows this person (they were blocked, or it was removed) leaves the phone then, not hours later. Saying
 * nothing about why, it reveals no block.
 */
@Composable
fun RefreshPeopleOnOpen(key: Any) {
    val context = LocalContext.current
    val people = remember { runCatching { EntryPointAccessors.fromApplication(context.applicationContext, ReportingEntryPoint::class.java).peopleDirectory() }.getOrNull() }
    androidx.compose.runtime.LaunchedEffect(key) { runCatching { people?.refresh() } }
}

/**
 * Block, with every effect said before it happens (docs/security/blocking-policy.md, approved 2026-11-29). The
 * location line appears only when this person shares their location with them. [onAlsoReport] opens reporting after
 * a successful block when the box was ticked; blocking never reports by itself.
 */
@Composable
fun BlockDialog(
    account: AccountId,
    name: String,
    sharingLocationWithThem: Boolean,
    onDismiss: () -> Unit,
    onAlsoReport: () -> Unit,
    directory: BlockDirectory? = rememberBlockDirectory()
) {
    var alsoReport by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<BlockOutcome?>(null) }
    val scope = rememberCoroutineScope()
    val done = result as? BlockOutcome.Done
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        modifier = Modifier.testTag("block.dialog"),
        title = { Text(if (done != null) stringResource(R.string.block_done_title, name) else stringResource(R.string.block_title, name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                if (done != null) {
                    Text(stringResource(R.string.block_done_body, name))
                    if (done.stoppedSharingIn > 0) Text(stringResource(R.string.block_done_location, name))
                } else {
                    Text(stringResource(R.string.block_effect_contact, name))
                    if (sharingLocationWithThem) Text(stringResource(R.string.block_effect_location, name), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("block.effect.location"))
                    Text(stringResource(R.string.block_effect_circles), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.block_effect_private, name), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = alsoReport, role = Role.Checkbox, onValueChange = { alsoReport = it }).testTag("block.alsoReport")
                    ) {
                        Checkbox(checked = alsoReport, onCheckedChange = null)
                        Text(stringResource(R.string.block_also_report, name))
                    }
                    when (result) {
                        BlockOutcome.Unreachable -> Text(stringResource(R.string.block_failed_offline), color = MaterialTheme.colorScheme.error)
                        BlockOutcome.Refused, BlockOutcome.NoServer -> Text(stringResource(R.string.block_failed), color = MaterialTheme.colorScheme.error)
                        else -> Unit
                    }
                }
            }
        },
        confirmButton = {
            if (done != null) {
                TextButton(onClick = { onDismiss(); if (alsoReport) onAlsoReport() }, modifier = Modifier.testTag("block.ok")) {
                    Text(stringResource(if (alsoReport) R.string.block_continue_to_report else R.string.block_ok))
                }
            } else {
                TextButton(
                    enabled = !working && directory != null,
                    onClick = {
                        working = true
                        scope.launch { result = directory?.block(account, name) ?: BlockOutcome.NoServer; working = false }
                    },
                    modifier = Modifier.testTag("block.confirm")
                ) { Text(stringResource(R.string.block_confirm), color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { if (done == null) TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.block_cancel)) } }
    )
}

/** Unblock, saying what comes back and what does not (location stays private until shared again). */
@Composable
fun UnblockDialog(account: AccountId, name: String, onDismiss: () -> Unit, directory: BlockDirectory? = rememberBlockDirectory()) {
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        modifier = Modifier.testTag("unblock.dialog"),
        title = { Text(stringResource(R.string.unblock_title, name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Text(stringResource(R.string.unblock_body, name))
                Text(stringResource(R.string.unblock_location, name), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (failed) Text(stringResource(R.string.block_failed_offline), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !working && directory != null, modifier = Modifier.testTag("unblock.confirm"), onClick = {
                working = true
                scope.launch {
                    val r = directory?.unblock(account) ?: BlockOutcome.NoServer
                    working = false
                    if (r is BlockOutcome.Done) onDismiss() else failed = true
                }
            }) { Text(stringResource(R.string.unblock_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.block_cancel)) } }
    )
}
