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
 * Nothing exists yet — as distinct from something failing. An empty state should always
 * offer the action that would fill it, so it reads as a starting point rather than a
 * dead end.
 */
@Composable
fun EmptyState(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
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
        if (actionLabel != null && onAction != null) {
            Button(onClick = onAction) {
                Text(text = actionLabel)
            }
        }
    }
}

@Preview(name = "Empty · light", showBackground = true)
@Composable
private fun EmptyStatePreviewLight() {
    CiravaTheme(darkTheme = false) {
        EmptyState(
            title = "No circles yet",
            description = "A circle is a group of people who agree to share with each other.",
            actionLabel = "Create a circle",
            onAction = {}
        )
    }
}

@Preview(name = "Empty · dark", showBackground = true)
@Composable
private fun EmptyStatePreviewDark() {
    CiravaTheme(darkTheme = true) {
        EmptyState(
            title = "No circles yet",
            description = "A circle is a group of people who agree to share with each other.",
            actionLabel = "Create a circle",
            onAction = {}
        )
    }
}
