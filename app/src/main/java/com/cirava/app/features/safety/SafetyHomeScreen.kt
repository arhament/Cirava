package com.cirava.app.features.safety

import com.cirava.app.core.text.raw
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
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
    onBack: (() -> Unit)?,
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
        onRequestHelp = { host.requestHelp(it) },
        onRequestHelpSharing = { circle, share -> host.requestHelp(circle, share) },
        canShareLocation = host.canShareLocationOnHelp,
        onSayImHere = if (host.canSayImHere) host::sayImHere else null,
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
    onBack: (() -> Unit)?,
    onStartCheckIn: () -> Unit,
    onCompleteSession: (SafetySessionId) -> Unit,
    onCancelSession: (SafetySessionId) -> Unit,
    onResolveAlert: (SafetyAlertId) -> Unit,
    onRequestHelp: (CircleId) -> Unit,
    onOpenAlert: (SafetyAlertId) -> Unit,
    onOpenSettings: () -> Unit,
    onReset: () -> Unit,
    /** Ask for help with the "see where I am" choice (5 Dec 2026). Null: the plain [onRequestHelp]. */
    onRequestHelpSharing: ((CircleId, Boolean) -> Unit)? = null,
    /** Whether the help dialog may offer to share the person's location for an hour. */
    canShareLocation: Boolean = false,
    /** One tap "I'm here" into a circle's chat (5 Dec 2026). Null: no button. */
    onSayImHere: ((CircleId) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            com.cirava.app.core.design.component.ScreenHeader(title = stringResource(R.string.safety_home_safety), onBack = onBack) {
                TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.safety_home_settings)) }
            }

            when (state) {
                SafetyOverviewState.NoSession -> CiravaStateContainer {
                    Text(stringResource(R.string.safety_home_sign_in_to_use_safety_features), style = MaterialTheme.typography.titleMedium)
                }
                SafetyOverviewState.Loading -> Unit
                is SafetyOverviewState.Unavailable -> ErrorState(
                    title = if (state.status == SafetyStoreStatus.KeyUnavailable) stringResource(R.string.safety_home_safety_records_can_t_be_unlocked) else stringResource(R.string.safety_home_safety_records_can_t_be_read),
                    description = stringResource(R.string.safety_home_records_failed_integrity),
                    retryLabel = stringResource(R.string.safety_home_clear_safety_records),
                    onRetry = onReset
                )
                is SafetyOverviewState.Content -> OverviewContent(state, remoteDeliveryAvailable, onStartCheckIn, onCompleteSession, onCancelSession, onResolveAlert, onRequestHelpSharing ?: { c, _ -> onRequestHelp(c) }, onOpenAlert, canShareLocation, onSayImHere)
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
    onRequestHelp: (CircleId, Boolean) -> Unit,
    onOpenAlert: (SafetyAlertId) -> Unit,
    canShareLocation: Boolean = false,
    onSayImHere: ((CircleId) -> Unit)? = null
) {
    var helpDialog by remember { mutableStateOf(false) }
    var imHereDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CiravaSpacing.lg)
            .padding(bottom = CiravaSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
            DegradedBanner(message = stringResource(R.string.safety_home_alerts_stay_on_this_phone_for_now), detail = it.resolve())
        }

        state.activeSession?.let { session ->
            ActiveSessionCard(session, state.activeCircleName?.resolve(), state.now, onCompleteSession, onCancelSession)
        }

        // Each card acts on its own alert, by id: never "whatever is open".
        state.myOpenAlerts.forEach { row -> AlertCard(row, onOpenAlert, actionLabel = stringResource(R.string.safety_home_i_m_okay), onAction = { onResolveAlert(row.alert.id) }) }
        state.audienceOpenAlerts.forEach { row -> AlertCard(row, onOpenAlert, actionLabel = null, onAction = null) }

        if (state.activeSession == null) {
            if (state.audiences.isEmpty()) {
                EmptyState(
                    title = stringResource(R.string.safety_home_a_check_in_needs_someone_to_check_on_you),
                    description = stringResource(R.string.safety_home_create_or_join_a_circle_first_the_people)
                )
            } else {
                Button(onClick = onStartCheckIn, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_home_start_a_check_in)) }
                OutlinedButton(onClick = { helpDialog = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_home_ask_for_help)) }
            }
        } else if (state.audiences.isNotEmpty()) {
            OutlinedButton(onClick = { helpDialog = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_home_ask_for_help)) }
        }

        // The everyday check-in: not a timer, just "I got here". One circle: one tap. Several: say which.
        if (onSayImHere != null && state.audiences.isNotEmpty()) {
            OutlinedButton(
                onClick = { if (state.audiences.size == 1) onSayImHere(state.audiences.first().circle.id) else imHereDialog = true },
                modifier = Modifier.fillMaxWidth().testTag("safety.imHere")
            ) { Text(stringResource(R.string.safety_home_im_here)) }
            Text(stringResource(R.string.safety_home_im_here_detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Text(SafetyCopy.EMERGENCY_LINE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (state.recentSessions.isNotEmpty() || state.recentAlerts.isNotEmpty()) {
            HorizontalDivider()
            Text(stringResource(R.string.safety_home_recent), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            state.recentAlerts.forEach { row ->
                Text(
                    stringResource(R.string.safety_home_alert_title_state, SafetyCopy.alertTitle(row).resolve(), SafetyCopy.alertState(row.alert).resolve()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // A full-width row at least 48 dp tall: it was a bare line of text, hard to hit.
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onOpenAlert(row.alert.id) }.wrapContentHeight(Alignment.CenterVertically)
                )
            }
            state.recentSessions.forEach { session ->
                Text(SafetyCopy.sessionSummary(session).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(stringResource(R.string.safety_home_kept_for_7_days_on_this_phone_then_remov), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (helpDialog) {
        AskForHelpDialog(
            remoteDeliveryAvailable = remoteDeliveryAvailable,
            audiences = state.audiences,
            canShareLocation = canShareLocation,
            onConfirm = { circle, share -> helpDialog = false; onRequestHelp(circle, share) },
            onDismiss = { helpDialog = false }
        )
    }

    if (imHereDialog && onSayImHere != null) {
        // Tapping a circle sends to it: the button already said what will happen.
        AlertDialog(
            onDismissRequest = { imHereDialog = false },
            title = { Text(stringResource(R.string.safety_home_im_here_which_circle)) },
            text = {
                Column {
                    state.audiences.forEach { option ->
                        TextButton(
                            onClick = { imHereDialog = false; onSayImHere(option.circle.id) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(option.circle.displayName, modifier = Modifier.fillMaxWidth()) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { imHereDialog = false }) { Text(stringResource(R.string.safety_home_not_now)) } }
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
    val remaining = SafetyCopy.remaining(session, now).resolve()
    val kind = SafetyCopy.kind(session.kind).resolve()
    val circle = circleName ?: stringResource(R.string.safety_home_a_circle)
    val description = stringResource(R.string.safety_home_session_description, kind, circle, remaining)
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            Text(stringResource(R.string.safety_home_check_in_running), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.safety_home_session_line, kind, circle, SafetyCopy.time(session.expectedUntil)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(remaining, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            session.note?.let { Text(stringResource(R.string.safety_home_note, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Button(onClick = { onComplete(session.id) }) { Text(stringResource(R.string.safety_home_i_m_okay)) }
                TextButton(onClick = { onCancel(session.id) }) { Text(stringResource(R.string.safety_home_cancel_check_in)) }
            }
        }
    }
}

@Composable
private fun AlertCard(row: AlertRow, onOpen: (SafetyAlertId) -> Unit, actionLabel: String?, onAction: (() -> Unit)?) {
    val title = SafetyCopy.alertTitle(row).resolve()
    val state = SafetyCopy.alertState(row.alert).resolve()
    val cardDescription = stringResource(R.string.safety_home_alert_description, title, state)
    Surface(
        tonalElevation = CiravaElevation.floating,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(row.alert.id) }
            .semantics {
                contentDescription = cardDescription
                liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
            }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(state, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(SafetyCopy.delivery(row.alert).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction, modifier = Modifier.padding(top = CiravaSpacing.xs)) { Text(actionLabel) }
            } else {
                TextButton(onClick = { onOpen(row.alert.id) }) { Text(stringResource(R.string.safety_home_open)) }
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
    onConfirm: (CircleId, Boolean) -> Unit,
    onDismiss: () -> Unit,
    /** Offer "let them see where I am for the next hour" (on by default: in a moment of need, being found matters). */
    canShareLocation: Boolean = false
) {
    // The person's choice outlives the list: until they choose, the first circle is offered; once
    // they have, a vanished choice is cleared and said, never swapped for another circle.
    var chosen by remember { mutableStateOf<CircleId?>(null) }
    var share by remember { mutableStateOf(true) }
    val chosenGone = chosen != null && audiences.none { it.circle.id == chosen }
    val selected = if (chosenGone) null else audiences.firstOrNull { it.circle.id == chosen } ?: audiences.firstOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.safety_home_ask_for_help_2)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                if (selected == null) {
                    Text(
                        (if (chosenGone && audiences.isNotEmpty()) SafetyCopy.CHOSEN_CIRCLE_GONE else SafetyCopy.NO_AUDIENCE_FOR_HELP).resolve(),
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
                    Text(stringResource(R.string.safety_home_this_records_a_request_for_help_for_the))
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
                        Text(stringResource(R.string.safety_home_circle_named, selected.circle.displayName), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (canShareLocation) {
                        val shareLabel = stringResource(R.string.safety_home_share_location_for_an_hour, selected.circle.displayName)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(value = share, role = Role.Switch, onValueChange = { share = it })
                                .testTag("safety.help.shareLocation")
                        ) {
                            Text(shareLabel, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            // The row carries the toggle and its name; the switch itself is only the picture of it.
                            Switch(checked = share, onCheckedChange = null)
                        }
                        Text(
                            stringResource(R.string.safety_home_share_location_for_an_hour_detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
                    Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (selected != null) Button(onClick = { onConfirm(selected.circle.id, canShareLocation && share) }) { Text(stringResource(R.string.safety_home_yes_ask_for_help)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (selected == null) stringResource(R.string.safety_home_close) else stringResource(R.string.safety_home_not_now)) } }
    )
}

@Preview(name = "Safety home · active", showBackground = true)
@Composable
private fun ActivePreview() {
    val now = Instant.parse("2026-09-16T12:00:00Z")
    val me = AccountId("acct_me")
    val circle = Circle(CircleId("c1"), stringResource(R.string.safety_home_family), CircleKind.Permanent, me, now.minusSeconds(3600))
    CiravaTheme {
        SafetyHomeContent(
            state = SafetyOverviewState.Content(
                activeSession = SafetySession(SafetySessionId("s1"), me, circle.id, SafetySessionKind.Journey(stringResource(R.string.safety_home_the_station)), stringResource(R.string.safety_home_back_by_ten), now, now.plusSeconds(2520)),
                activeCircleName = stringResource(R.string.safety_home_family).raw(),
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
