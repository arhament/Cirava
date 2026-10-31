package com.cirava.app.core.design.component

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.ui.theme.CiravaTheme

/**
 * Asks for a permission by first explaining what it buys the user.
 *
 * Cirava earns permissions rather than demanding them: [benefit] states what becomes
 * possible, and nothing here implies the app is broken without it. A denial is a valid
 * answer, so [onDismiss] always exists and the surrounding screen must remain usable.
 *
 * This component only presents the rationale. The platform request itself belongs to
 * the feature that needs it (LocationScreen is the first), so permission flows stay owned by the
 * domain that can actually explain the consequences of denial.
 */
@Composable
fun PermissionPrompt(
    title: String,
    benefit: String,
    grantLabel: String,
    modifier: Modifier = Modifier,
    onGrant: () -> Unit,
    dismissLabel: String? = null,
    onDismiss: (() -> Unit)? = null
) {
    CiravaStateContainer(modifier = modifier) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Text(
            text = benefit,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Button(onClick = onGrant) {
            Text(text = grantLabel)
        }
        if (dismissLabel != null && onDismiss != null) {
            TextButton(onClick = onDismiss) {
                Text(text = dismissLabel)
            }
        }
    }
}

@Preview(name = "Permission · light", showBackground = true)
@Composable
private fun PermissionPromptPreviewLight() {
    CiravaTheme(darkTheme = false) {
        PermissionPrompt(
            title = stringResource(R.string.permission_prompt_share_your_location_with_your_circle),
            benefit = "Your circle sees where you are only while you're sharing, and you can " +
                "see exactly who's looking.",
            grantLabel = stringResource(R.string.permission_prompt_choose_what_to_share),
            onGrant = {},
            dismissLabel = stringResource(R.string.permission_prompt_not_now),
            onDismiss = {}
        )
    }
}

@Preview(name = "Permission · dark", showBackground = true)
@Composable
private fun PermissionPromptPreviewDark() {
    CiravaTheme(darkTheme = true) {
        PermissionPrompt(
            title = stringResource(R.string.permission_prompt_share_your_location_with_your_circle),
            benefit = "Your circle sees where you are only while you're sharing, and you can " +
                "see exactly who's looking.",
            grantLabel = stringResource(R.string.permission_prompt_choose_what_to_share),
            onGrant = {},
            dismissLabel = stringResource(R.string.permission_prompt_not_now),
            onDismiss = {}
        )
    }
}
