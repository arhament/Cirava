package com.cirava.app.features.safety

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState

/**
 * One alert, re-authorized on every read. The subject sees "I'm okay" / "Withdraw";
 * an audience member sees "I've seen this" and the way to the map — where the
 * subject's position is visible only if they chose to share it (docs/adr/0012).
 */
@Composable
fun SafetyAlertScreen(
    host: SafetyHost,
    alertId: SafetyAlertId,
    onBack: () -> Unit,
    onOpenMap: () -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(alertId) { host.selectAlert(alertId) }
    LifecycleStartEffect(host) {
        host.screenStarted()
        onStopOrDispose { host.screenStopped() }
    }
    val state by host.alertDetail.collectAsStateWithLifecycle()
    SafetyAlertContent(
        state = state,
        onBack = onBack,
        onAcknowledge = { host.acknowledge(alertId) },
        onConfirmOkay = { host.resolve(alertId, SafetyAlertResolution.ConfirmedOkay) },
        onWithdraw = { host.resolve(alertId, SafetyAlertResolution.Withdrawn) },
        onOpenMap = onOpenMap,
        remoteDeliveryAvailable = host.remoteDeliveryAvailable,
        modifier = modifier
    )
}

@Composable
fun SafetyAlertContent(
    /** Whether Cirava can actually carry an alert to another phone (docs/adr/0045). */
    remoteDeliveryAvailable: Boolean,
    state: SafetyAlertDetailState,
    onBack: () -> Unit,
    onAcknowledge: () -> Unit,
    onConfirmOkay: () -> Unit,
    onWithdraw: () -> Unit,
    onOpenMap: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink("Safety", onClick = onBack)
            when (state) {
                SafetyAlertDetailState.Loading -> Unit
                SafetyAlertDetailState.Unavailable -> CiravaStateContainer {
                    Text("This isn't available to you any more", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "The alert no longer exists, or you're no longer in the circle it was for. Nothing from it is shown.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is SafetyAlertDetailState.Content -> {
                    val row = state.row
                    val alert = row.alert
                    Text(SafetyCopy.alertTitle(row), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text("Raised at ${SafetyCopy.time(alert.createdAt)} · ${SafetyCopy.alertState(alert)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.session?.let { session ->
                        Text(
                            "${SafetyCopy.kind(session.kind)} · due ${SafetyCopy.time(session.expectedUntil)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        SafetyCopy.missedGap(session)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (row.isMine) session.note?.let { Text("Your note: $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }

                    HorizontalDivider()
                    Text("Who's been told", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(SafetyCopy.delivery(alert), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
                        DegradedBanner(message = "No remote delivery yet", detail = it)
                    }

                    if (alert.state != SafetyAlertState.Resolved) {
                        HorizontalDivider()
                        if (row.isMine) {
                            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                Button(onClick = onConfirmOkay) { Text("I'm okay") }
                                OutlinedButton(onClick = onWithdraw) { Text("Withdraw") }
                            }
                        } else {
                            if (row.acknowledgedByMe) {
                                Text("You've acknowledged this.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            } else {
                                Button(onClick = onAcknowledge, modifier = Modifier.fillMaxWidth()) { Text("I've seen this") }
                            }
                            OutlinedButton(onClick = onOpenMap, modifier = Modifier.fillMaxWidth()) { Text("Open the map") }
                            Text(
                                "Their position is on the map only if they chose to share it with you. This alert carries no location.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(SafetyCopy.EMERGENCY_LINE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
