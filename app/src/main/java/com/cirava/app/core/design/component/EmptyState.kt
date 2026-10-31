package com.cirava.app.core.design.component

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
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
            title = stringResource(R.string.empty_state_no_circles_yet),
            description = stringResource(R.string.empty_state_a_circle_is_a_group_of_people_who_agree),
            actionLabel = stringResource(R.string.empty_state_create_a_circle),
            onAction = {}
        )
    }
}

@Preview(name = "Empty · dark", showBackground = true)
@Composable
private fun EmptyStatePreviewDark() {
    CiravaTheme(darkTheme = true) {
        EmptyState(
            title = stringResource(R.string.empty_state_no_circles_yet),
            description = stringResource(R.string.empty_state_a_circle_is_a_group_of_people_who_agree),
            actionLabel = stringResource(R.string.empty_state_create_a_circle),
            onAction = {}
        )
    }
}
