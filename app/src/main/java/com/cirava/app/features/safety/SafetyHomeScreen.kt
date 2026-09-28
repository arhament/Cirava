package com.cirava.app.features.safety

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.core.design.component.ErrorState
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetyStoreStatus
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant

/**
 * The safety entry point. One calm screen: what is running, what needs attention,
 * the two actions (start a check-in, ask for help), and — always — what this phone
 * can and cannot do for anyone else.
 */
@Composable
fun SafetyHomeScreen(
    host: SafetyHost,
    onBack: () -> Unit,
    onStartCheckIn: () -> Unit,
    onOpenAlert: (SafetyAlertId) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.overview.collectAsStateWithLifecycle()
    LifecycleStartEffect(host) {
        host.screenStarted()
        onStopOrDispose { host.screenStopped() }
    }
    SafetyHomeContent(
        state = state,
        onBack = onBack,
        onStartCheckIn = onStartCheckIn,
        onCompleteSession = host::completeSession,
        onCancelSession = host::cancelSession,
        onResolveAlert = { id -> host.resolve(id, SafetyAlertResolution.ConfirmedOkay) },
        onRequestHelp = host::requestHelp,
        onOpenAlert = onOpenAlert,
        onOpenSettings = onOpenSettings,
        onReset = host::resetStore,
        remoteDeliveryAvailable = host.remoteDeliveryAvailable,
        modifier = modifier
    )
}

@Composable
fun SafetyHomeContent(
    /** Whether Cirava can actually carry an alert to another phone (docs/adr/0045). */
    remoteDeliveryAvailable: Boolean,
    state: SafetyOverviewState,
    onBack: () -> Unit,
    onStartCheckIn: () -> Unit,
    onCompleteSession: (SafetySessionId) -> Unit,
    onCancelSession: (SafetySessionId) -> Unit,
    onResolveAlert: (SafetyAlertId) -> Unit,
    onRequestHelp: (CircleId) -> Unit,
    onOpenAlert: (SafetyAlertId) -> Unit,
    onOpenSettings: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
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
                TextButton(onClick = onBack) { Text("Circles") }
                Text("Safety", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenSettings) { Text("Settings") }
            }

            when (state) {
                SafetyOverviewState.NoSession -> CiravaStateContainer {
                    Text("Sign in to use safety features", style = MaterialTheme.typography.titleMedium)
                }
                SafetyOverviewState.Loading -> Unit
                is SafetyOverviewState.Unavailable -> ErrorState(
                    title = if (state.status == SafetyStoreStatus.KeyUnavailable) "Safety records can't be unlocked" else "Safety records can't be read",
                    description = "The stored safety records on this phone failed their integrity check. Nothing from them is shown. " +
                        "You can clear them and start again; nothing else in Cirava is affected.",
                    retryLabel = "Clear safety records",
                    onRetry = onReset
                )
                is SafetyOverviewState.Content -> OverviewContent(state, remoteDeliveryAvailable, onStartCheckIn, onCompleteSession, onCancelSession, onResolveAlert, onRequestHelp, onOpenAlert)
            }
        }
    }
}

@Composable
private fun OverviewContent(
    state: SafetyOverviewState.Content,
    remoteDeliveryAvailable: Boolean,
    onStartCheckIn: () -> Unit,
    onCompleteSession: (SafetySessionId) -> Unit,
    onCancelSession: (SafetySessionId) -> Unit,
    onResolveAlert: (SafetyAlertId) -> Unit,
    onRequestHelp: (CircleId) -> Unit,
    onOpenAlert: (SafetyAlertId) -> Unit
) {
    var helpDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CiravaSpacing.lg)
            .padding(bottom = CiravaSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
            DegradedBanner(message = "Alerts stay on this phone on this build", detail = it)
        }

        state.activeSession?.let { session ->
            ActiveSessionCard(session, state.activeCircleName, state.now, onCompleteSession, onCancelSession)
        }

        // Each card acts on its own alert, by id: never "whatever is open".
        state.myOpenAlerts.forEach { row -> AlertCard(row, onOpenAlert, actionLabel = "I'm okay", onAction = { onResolveAlert(row.alert.id) }) }
        state.audienceOpenAlerts.forEach { row -> AlertCard(row, onOpenAlert, actionLabel = null, onAction = null) }

        if (state.activeSession == null) {
            if (state.audiences.isEmpty()) {
                EmptyState(
                    title = "A check-in needs someone to check on you",
                    description = "Create or join a circle first. The people in it are who Cirava will wait on."
                )
            } else {
                Button(onClick = onStartCheckIn, modifier = Modifier.fillMaxWidth()) { Text("Start a check-in") }
                OutlinedButton(onClick = { helpDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Ask for help") }
            }
        } else if (state.audiences.isNotEmpty()) {
            OutlinedButton(onClick = { helpDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Ask for help") }
        }

        Text(SafetyCopy.EMERGENCY_LINE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (state.recentSessions.isNotEmpty() || state.recentAlerts.isNotEmpty()) {
            HorizontalDivider()
            Text("Recent", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            state.recentAlerts.forEach { row ->
                Text(
                    "${SafetyCopy.alertTitle(row)} · ${SafetyCopy.alertState(row.alert)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable { onOpenAlert(row.alert.id) }
                )
            }
            state.recentSessions.forEach { session ->
                Text(SafetyCopy.sessionSummary(session), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("Kept for 7 days on this phone, then removed.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (helpDialog) {
        AskForHelpDialog(
            remoteDeliveryAvailable = remoteDeliveryAvailable,
            audiences = state.audiences,
            onConfirm = { circle -> helpDialog = false; onRequestHelp(circle) },
            onDismiss = { helpDialog = false }
        )
    }
}

@Composable
private fun ActiveSessionCard(
    session: SafetySession,
    circleName: String?,
    now: Instant,
    onComplete: (SafetySessionId) -> Unit,
    onCancel: (SafetySessionId) -> Unit
) {
    val remaining = SafetyCopy.remaining(session, now)
    val description = "${SafetyCopy.kind(session.kind)}, ${circleName ?: "a circle"} is waiting, $remaining"
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            Text("Check-in running", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "${SafetyCopy.kind(session.kind)} · ${circleName ?: "a circle"} is waiting · until ${SafetyCopy.time(session.expectedUntil)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(remaining, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            session.note?.let { Text("Note: $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Button(onClick = { onComplete(session.id) }) { Text("I'm okay") }
                TextButton(onClick = { onCancel(session.id) }) { Text("Cancel check-in") }
            }
        }
    }
}

@Composable
private fun AlertCard(row: AlertRow, onOpen: (SafetyAlertId) -> Unit, actionLabel: String?, onAction: (() -> Unit)?) {
    val title = SafetyCopy.alertTitle(row)
    Surface(
        tonalElevation = CiravaElevation.floating,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(row.alert.id) }
            .semantics { contentDescription = "$title, ${SafetyCopy.alertState(row.alert)}" }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(SafetyCopy.alertState(row.alert), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(SafetyCopy.delivery(row.alert), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction, modifier = Modifier.padding(top = CiravaSpacing.xs)) { Text(actionLabel) }
            } else {
                TextButton(onClick = { onOpen(row.alert.id) }) { Text("Open") }
            }
        }
    }
}

/**
 * Two deliberate steps: choose who, then confirm. Nothing happens on the first tap.
 *
 * The audience list is live — a circle can end, or a membership, while this is open —
 * so it is never indexed blindly: the chosen circle is re-validated against the current
 * list on every composition, and an emptied list becomes an explicit "nobody to ask"
 * state with the confirm action gone, never a crash.
 */
@Composable
internal fun AskForHelpDialog(
    audiences: List<AudienceOption>,
    remoteDeliveryAvailable: Boolean,
    onConfirm: (CircleId) -> Unit,
    onDismiss: () -> Unit
) {
    // The person's choice outlives the list: until they choose, the first circle is offered; once
    // they have, a vanished choice is cleared and said, never swapped for another circle.
    var chosen by remember { mutableStateOf<CircleId?>(null) }
    val chosenGone = chosen != null && audiences.none { it.circle.id == chosen }
    val selected = if (chosenGone) null else audiences.firstOrNull { it.circle.id == chosen } ?: audiences.firstOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ask for help?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                if (selected == null) {
                    Text(
                        if (chosenGone && audiences.isNotEmpty()) SafetyCopy.CHOSEN_CIRCLE_GONE else SafetyCopy.NO_AUDIENCE_FOR_HELP,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (chosenGone && audiences.isNotEmpty()) {
                        audiences.forEach { option ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable { chosen = option.circle.id }
                            ) {
                                RadioButton(selected = false, onClick = { chosen = option.circle.id })
                                Text(option.circle.displayName, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                } else {
                    Text("This records a request for help for the circle you choose. It is not an emergency call.")
                    if (audiences.size > 1) {
                        audiences.forEach { option ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable { chosen = option.circle.id }
                            ) {
                                RadioButton(selected = selected.circle.id == option.circle.id, onClick = { chosen = option.circle.id })
                                Text(option.circle.displayName, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else {
                        Text("Circle: ${selected.circle.displayName}", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (selected != null) Button(onClick = { onConfirm(selected.circle.id) }) { Text("Yes, ask for help") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (selected == null) "Close" else "Not now") } }
    )
}

@Preview(name = "Safety home · active", showBackground = true)
@Composable
private fun ActivePreview() {
    val now = Instant.parse("2026-09-16T12:00:00Z")
    val me = AccountId("acct_me")
    val circle = Circle(CircleId("c1"), "Family", CircleKind.Permanent, me, now.minusSeconds(3600))
    CiravaTheme {
        SafetyHomeContent(
            state = SafetyOverviewState.Content(
                activeSession = SafetySession(SafetySessionId("s1"), me, circle.id, SafetySessionKind.Journey("the station"), "Back by ten", now, now.plusSeconds(2520)),
                activeCircleName = "Family",
                myOpenAlerts = emptyList(),
                audienceOpenAlerts = emptyList(),
                recentSessions = emptyList(),
                recentAlerts = emptyList(),
                audiences = listOf(AudienceOption(circle, 2)),
                now = now
            ),
            onBack = {}, onStartCheckIn = {}, onCompleteSession = {}, onCancelSession = {}, onResolveAlert = {}, onRequestHelp = {}, onOpenAlert = {}, onOpenSettings = {}, onReset = {}, remoteDeliveryAvailable = false
        )
    }
}
