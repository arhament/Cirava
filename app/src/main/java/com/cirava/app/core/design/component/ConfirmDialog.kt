package com.cirava.app.core.design.component

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.cirava.app.R

/**
 * "Are you sure?" for something that cannot be taken back with a tap (2026-11-23).
 *
 * Calling off a gathering (which now tells the whole circle), deleting a saved place and deleting an
 * automation each happened on a single tap. One dialog, so the question reads the same everywhere.
 */
@Composable
fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    tag: String
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }, modifier = Modifier.testTag("$tag.confirm")) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("$tag.dismiss")) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
