package com.cirava.app.core.design.component

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.ui.theme.CiravaTheme

/**
 * Something failed.
 *
 * [description] should say what failed in the user's terms and, where known, what it
 * means for them. Retry is offered only when retrying could actually help: a button
 * that cannot fix anything erodes trust faster than an honest dead end.
 */
@Composable
fun ErrorState(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    retryLabel: String? = null,
    onRetry: (() -> Unit)? = null
) {
    CiravaStateContainer(modifier = modifier) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (retryLabel != null && onRetry != null) {
            Button(onClick = onRetry) {
                Text(text = retryLabel)
            }
        }
    }
}

@Preview(name = "Error · light", showBackground = true)
@Composable
private fun ErrorStatePreviewLight() {
    CiravaTheme(darkTheme = false) {
        ErrorState(
            title = "Couldn't refresh",
            description = "Cirava couldn't reach the server. Locations shown may be out of date.",
            retryLabel = "Try again",
            onRetry = {}
        )
    }
}

@Preview(name = "Error · dark", showBackground = true)
@Composable
private fun ErrorStatePreviewDark() {
    CiravaTheme(darkTheme = true) {
        ErrorState(
            title = "Couldn't refresh",
            description = "Cirava couldn't reach the server. Locations shown may be out of date.",
            retryLabel = "Try again",
            onRetry = {}
        )
    }
}
