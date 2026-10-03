package com.cirava.app.features.circles

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.CircleLifecycle
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant

/**
 * What circles am I in, what am I in them, and which ones end. Not a dashboard: a
 * list where the kind, the role, and the ending are readable at a glance and never
 * encoded by colour alone.
 */
@Composable
fun CirclesOverviewScreen(
    state: CirclesOverviewState,
    now: Instant,
    onCreate: () -> Unit,
    onOpen: (CircleId) -> Unit,
    onOpenAccount: () -> Unit,
    onOpenLocation: () -> Unit,
    onOpenMap: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSafety: (() -> Unit)? = null,
    /** One line about a running check-in or an open alert; null keeps the screen a plain list. */
    safetyStatus: String? = null,
    onOpenDriving: (() -> Unit)? = null,
    /** Automation (docs/adr/0046). Null when this build has no automation stack at all. */
    onOpenAutomations: (() -> Unit)? = null,
    /** One line while driving mode is on; null otherwise. */
    drivingStatus: String? = null,
    onOpenMessages: (() -> Unit)? = null,
    /** One line while there are unread messages; null otherwise. */
    messagesStatus: String? = null,
    /** Whether what is shown is what the server currently says; null hides the line (docs/adr/0034). */
    syncStatus: SyncStatusLine? = null,
    onJoin: (() -> Unit)? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Circles", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                // Wraps onto a second line on narrow phones rather than clipping the last entry.
                FlowRow(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                    if (onOpenSafety != null) TextButton(onClick = onOpenSafety) { Text("Safety") }
                    if (onOpenDriving != null) TextButton(onClick = onOpenDriving) { Text("Driving") }
                    if (onOpenAutomations != null) TextButton(onClick = onOpenAutomations, modifier = Modifier.testTag("circles.automations")) { Text("Automations") }
                    if (onOpenMessages != null) TextButton(onClick = onOpenMessages) { Text("Messages") }
                    TextButton(onClick = onOpenMap) { Text("Map") }
                    TextButton(onClick = onOpenLocation) { Text("Your location") }
                    TextButton(onClick = onOpenAccount) { Text("You") }
                }
            }
            if (safetyStatus != null && onOpenSafety != null) {
                Text(
                    safetyStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenSafety)
                        .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)
                )
            }
            if (drivingStatus != null && onOpenDriving != null) {
                Text(
                    drivingStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenDriving)
                        .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)
                )
            }
            if (messagesStatus != null && onOpenMessages != null) {
                Text(
                    messagesStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenMessages)
                        .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm)
                )
            }

            syncStatus?.let { line ->
                Text(
                    line.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (line.degraded) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (line.onRetry != null) Modifier.clickable(onClick = line.onRetry) else Modifier)
                        .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.xs)
                        .testTag("circles.sync")
                )
            }

            when (state) {
                CirclesOverviewState.NoSession -> CiravaStateContainer {
                    Text("Sign in to see your circles", style = MaterialTheme.typography.titleMedium)
                }
                CirclesOverviewState.Loading -> Unit
                is CirclesOverviewState.Content -> if (state.circles.isEmpty()) {
                    Column {
                        EmptyState(
                            title = "No circles yet",
                            description = "A circle is a group of people who agree to share with each other. " +
                                "Start with the people closest to you.",
                            actionLabel = "Create a circle",
                            onAction = onCreate
                        )
                        if (onJoin != null) {
                            TextButton(onClick = onJoin, modifier = Modifier.padding(horizontal = CiravaSpacing.lg).testTag("circles.join")) { Text("Join with an invitation link") }
                        }
                    }
                } else {
                    LazyColumn(
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm
                        ),
                        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
                    ) {
                        items(state.circles, key = { it.circle.id.value }) { summary ->
                            CircleRow(summary, now, onClick = { onOpen(summary.circle.id) })
                        }
                        item {
                            Button(
                                onClick = onCreate,
                                modifier = Modifier.padding(top = CiravaSpacing.md)
                            ) { Text("Create a circle") }
                            if (onJoin != null) {
                                TextButton(onClick = onJoin, modifier = Modifier.testTag("circles.join")) { Text("Join with an invitation link") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CircleRow(summary: CircleSummary, now: Instant, onClick: () -> Unit) {
    val kindLabel = CircleCopy.kind(summary.circle.kind, now)
    val statusLabel = when (summary.lifecycle) {
        CircleLifecycle.Active -> CircleCopy.membershipState(summary.myMembership.state)
        else -> CircleCopy.lifecycle(summary.lifecycle)
    }
    val description = "${summary.circle.displayName}, $kindLabel, you are ${CircleCopy.role(summary.myRole)}, $statusLabel"

    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(summary.circle.displayName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "$kindLabel · ${CircleCopy.role(summary.myRole)} · $statusLabel",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(name = "Overview · light", showBackground = true)
@Composable
private fun OverviewPreview() {
    val now = Instant.parse("2026-09-15T12:00:00Z")
    val me = AccountId("acct_me")
    fun m(c: CircleId, role: Role) = Membership(c, me, role, MembershipState.Active, now, now)
    val family = Circle(CircleId("c1"), "Family", CircleKind.Permanent, me, now)
    val trip = Circle(CircleId("c2"), "Hunza trip", CircleKind.Temporary(now.plusSeconds(3600 * 30)), me, now)
    CiravaTheme {
        CirclesOverviewScreen(
            state = CirclesOverviewState.Content(
                listOf(
                    CircleSummary(family, CircleLifecycle.Active, Role.Owner, m(family.id, Role.Owner)),
                    CircleSummary(trip, CircleLifecycle.Active, Role.Member, m(trip.id, Role.Member))
                )
            ),
            now = now, onCreate = {}, onOpen = {}, onOpenAccount = {}, onOpenLocation = {}, onOpenMap = {}
        )
    }
}

@Preview(name = "Overview · empty · dark", showBackground = true)
@Composable
private fun OverviewEmptyPreview() {
    CiravaTheme(darkTheme = true) {
        CirclesOverviewScreen(
            state = CirclesOverviewState.Content(emptyList()),
            now = Instant.EPOCH, onCreate = {}, onOpen = {}, onOpenAccount = {}, onOpenLocation = {}, onOpenMap = {}
        )
    }
}
