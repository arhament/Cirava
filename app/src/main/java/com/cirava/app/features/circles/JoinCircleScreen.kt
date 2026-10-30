package com.cirava.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.circle.InvitationLink
import com.cirava.app.ui.theme.CiravaTheme

/**
 * Where an invitation link lands (docs/adr/0034): opened from a `cirava://join/…`
 * link, or pasted by hand. What joining means is stated before the button — the same
 * words the inviter saw — and the server decides whether the link still opens anything.
 */
@Composable
fun JoinCircleScreen(
    initialLink: String?,
    canJoin: Boolean,
    onJoin: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var text by rememberSaveable(initialLink) { mutableStateOf(initialLink ?: "") }
    val token = InvitationLink.parse(text)

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink("Back", onClick = onBack)
            Text("Join a circle", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "Joining makes you a member: you'll see who else is in the circle and can leave whenever you want. " +
                    "It does not share your location or anything else — that's always a separate, explicit choice. " +
                    "A link works once; whoever sent it may need to confirm you.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!canJoin) {
                DegradedBanner(
                    message = "Joining isn't available on this build",
                    detail = "This build has no account service configured, so a link has nowhere to go."
                )
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Invitation link") },
                singleLine = true,
                enabled = canJoin,
                modifier = Modifier.fillMaxWidth().testTag("join.link")
            )
            if (text.isNotBlank() && token == null) {
                Text("That doesn't look like a Cirava invitation link.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Button(onClick = { onJoin(text) }, enabled = canJoin && token != null, modifier = Modifier.testTag("join.submit")) { Text("Join") }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun JoinPreview() {
    CiravaTheme { JoinCircleScreen(initialLink = "cirava://join/abcdefghijklmnopqrstuvwxyz0123456789", canJoin = true, onJoin = {}, onBack = {}) }
}
