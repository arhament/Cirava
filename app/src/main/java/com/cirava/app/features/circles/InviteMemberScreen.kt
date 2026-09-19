package com.cirava.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.circle.InvitationId
import com.cirava.app.domain.circle.InvitationLink
import androidx.compose.ui.platform.testTag
import com.cirava.app.domain.permission.Decision
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Duration
import java.time.Instant

/**
 * Creates and manages invitations. What joining means is stated before the button,
 * not after. Delivery is honestly unavailable: the invitation is real, revocable and
 * expiring, but nothing can carry it to another person until the account service
 * exists — so the token is never shown, because there is nothing to do with it.
 */
@Composable
fun InviteMemberScreen(
    state: CircleDetailState,
    now: Instant,
    onBack: () -> Unit,
    onCreateLink: () -> Unit,
    onRevoke: (InvitationId) -> Unit,
    modifier: Modifier = Modifier,
    /** False without a backend: a link would lead nowhere, so none is offered. */
    linksShareable: Boolean = false,
    onShare: (String) -> Unit = {}
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        val content = state as? CircleDetailState.Content
        if (content == null) {
            CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
                Text("This circle no longer exists", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onBack) { Text("Back") }
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            TextButton(onClick = onBack) { Text(content.circle.displayName) }
            Text("Invite people", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            Text(
                "Someone who joins ${content.circle.displayName} becomes a member. They'll see who else " +
                    "is in it and be able to leave whenever they want. Joining does not share their " +
                    "location or anything else — that's always a separate, explicit choice. An " +
                    "invitation link works once and expires in 7 days.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (!linksShareable) {
                DegradedBanner(
                    message = "Invitations can't be sent from this build",
                    detail = "This build has no account service configured. You can create and cancel " +
                        "invitations, but nothing can deliver them to another person."
                )
            } else {
                Text(
                    "Share a link through whatever you already use to reach that person. The link is the whole " +
                        "invitation: anyone who has it can join once, so send it only to them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(onClick = onCreateLink, enabled = content.canInvite.isAllowed) { Text("Create invitation link") }
            if (content.canInvite is Decision.Denied) {
                Text(CircleCopy.decision(content.canInvite), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            HorizontalDivider()
            Text("Pending", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            if (content.pendingInvitations.isEmpty()) {
                Text("No pending invitations", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            content.pendingInvitations.forEach { inv ->
                val left = Duration.between(now, inv.expiresAt)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            inv.recipient?.let { "Invitation for ${it.value}" } ?: "Link invitation",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Expires in ${CircleCopy.duration(left)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row {
                        if (linksShareable && inv.recipient == null && inv.token.expose() != com.cirava.app.data.circle.CircleCache.UNKNOWN_TOKEN) {
                            TextButton(onClick = { onShare(InvitationLink.build(inv.token)) }, modifier = Modifier.testTag("invite.share")) { Text("Share") }
                        }
                        if (content.canRevokeInvitation(inv).isAllowed) {
                            TextButton(onClick = { onRevoke(inv.id) }) { Text("Cancel") }
                        }
                    }
                }
            }
        }
    }
}

@Preview(name = "Invite · dark", showBackground = true)
@Composable
private fun InvitePreview() {
    CiravaTheme(darkTheme = true) {
        InviteMemberScreen(
            state = CircleDetailState.NotFound,
            now = Instant.EPOCH, onBack = {}, onCreateLink = {}, onRevoke = {}
        )
    }
}
