package com.cirava.app.features.safety

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.safety_alert_safety), onClick = onBack)
            when (state) {
                SafetyAlertDetailState.Loading -> Unit
                SafetyAlertDetailState.Unavailable -> CiravaStateContainer {
                    Text(stringResource(R.string.safety_alert_this_isn_t_available_to_you_any_more), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(R.string.safety_alert_the_alert_no_longer_exists_or_you_re_no),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is SafetyAlertDetailState.Content -> {
                    val row = state.row
                    val alert = row.alert
                    Text(SafetyCopy.alertTitle(row).resolve(), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.safety_alert_raised_at, SafetyCopy.time(alert.createdAt), SafetyCopy.alertState(alert).resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
                    state.session?.let { session ->
                        Text(
                            stringResource(R.string.safety_alert_kind_due, SafetyCopy.kind(session.kind).resolve(), SafetyCopy.time(session.expectedUntil)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        SafetyCopy.missedGap(session)?.let { Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (row.isMine) session.note?.let { Text(stringResource(R.string.safety_alert_your_note, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }

                    HorizontalDivider()
                    Text(stringResource(R.string.safety_alert_who_s_been_told), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(SafetyCopy.delivery(alert).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
                        DegradedBanner(message = stringResource(R.string.safety_alert_no_remote_delivery_yet), detail = it.resolve())
                    }

                    if (alert.state != SafetyAlertState.Resolved) {
                        HorizontalDivider()
                        if (row.isMine) {
                            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                                Button(onClick = onConfirmOkay) { Text(stringResource(R.string.safety_alert_i_m_okay)) }
                                OutlinedButton(onClick = onWithdraw) { Text(stringResource(R.string.safety_alert_withdraw)) }
                            }
                        } else {
                            if (row.acknowledgedByMe) {
                                Text(stringResource(R.string.safety_alert_you_ve_acknowledged_this), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            } else {
                                Button(onClick = onAcknowledge, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_alert_i_ve_seen_this)) }
                            }
                            OutlinedButton(onClick = onOpenMap, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_alert_open_the_map)) }
                            Text(
                                stringResource(R.string.safety_alert_their_position_is_on_the_map_only_if_the),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(SafetyCopy.EMERGENCY_LINE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
