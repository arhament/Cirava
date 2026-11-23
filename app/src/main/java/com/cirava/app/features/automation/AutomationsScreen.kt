package com.cirava.app.features.automation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.EmptyState

/**
 * The automations list (docs/adr/0046).
 *
 * A control centre rather than a developer console: every row is the sentence the person wrote, and
 * the only controls are on/off, open and delete. There is no JSON, no expression, and no internal
 * name anywhere on this screen — the sentence comes from the shared generator, so it is the same
 * sentence the builder previewed and the same one a notification will cite.
 */
@Composable
fun AutomationsScreen(
    state: AutomationListState,
    busy: Boolean,
    onBack: () -> Unit,
    onNew: () -> Unit,
    onOpen: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg).padding(bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.automations_back)) }
                Text(AutomationCopy.TITLE.resolve(), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onNew, enabled = state is AutomationListState.Content, modifier = Modifier.testTag("automations.new")) { Text(stringResource(R.string.automations_new)) }
            }

            when (state) {
                AutomationListState.Loading ->
                    Text(stringResource(R.string.automations_checking_with_cirava), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

                AutomationListState.Offline -> DegradedBanner(
                    message = AutomationCopy.OFFLINE_HEADLINE.resolve(),
                    detail = AutomationCopy.OFFLINE_DETAIL.resolve(),
                    actionLabel = stringResource(R.string.automations_try_again),
                    onAction = onRetry,
                    modifier = Modifier.testTag("automations.offline")
                )

                // Said plainly rather than shown as an empty list: automation needs a server, and a
                // circle rule has to run somewhere both phones are not.
                AutomationListState.Unavailable -> DegradedBanner(
                    message = AutomationCopy.UNAVAILABLE_HEADLINE.resolve(),
                    detail = AutomationCopy.UNAVAILABLE_DETAIL.resolve(),
                    modifier = Modifier.testTag("automations.unavailable")
                )

                is AutomationListState.Failed -> DegradedBanner(
                    message = stringResource(R.string.automations_something_went_wrong), detail = state.message.resolve(), actionLabel = stringResource(R.string.automations_try_again), onAction = onRetry
                )

                is AutomationListState.Content -> if (state.isEmpty) {
                    EmptyState(title = AutomationCopy.EMPTY_HEADLINE.resolve(), description = AutomationCopy.EMPTY_DETAIL.resolve())
                    Button(onClick = onNew, modifier = Modifier.fillMaxWidth().testTag("automations.newEmpty")) { Text(stringResource(R.string.automations_create_an_automation)) }
                } else {
                    if (state.mine.isNotEmpty()) {
                        Text(stringResource(R.string.automations_yours), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        state.mine.forEach { row ->
                            AutomationRowView(row, busy, onOpen, onSetEnabled, onDelete, canChange = true)
                        }
                    }
                    if (state.theirs.isNotEmpty()) {
                        HorizontalDivider()
                        Text(stringResource(R.string.automations_in_your_circles), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        // Visible but not changeable: a member who cannot see the circle's rules
                        // cannot understand why their phone buzzed, and a rule is still its author's.
                        Text(
                            stringResource(R.string.automations_set_up_by_other_people_you_can_see_what),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        state.theirs.forEach { row ->
                            AutomationRowView(row, busy, onOpen, onSetEnabled, onDelete, canChange = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutomationRowView(
    row: AutomationRow,
    busy: Boolean,
    onOpen: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    canChange: Boolean
) {
    val rowDescription = if (row.enabled) stringResource(R.string.automations_row_on, row.summary) else stringResource(R.string.automations_row_off, row.summary)
    Column(
        modifier = Modifier.fillMaxWidth().semantics {
            // The state is in the description, not only in the switch's position: this screen has to
            // be readable without sight and without colour.
            contentDescription = rowDescription
        },
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text(row.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    listOfNotNull(row.circleName ?: AutomationCopy.PERSONAL_SCOPE.resolve(), if (row.enabled) stringResource(R.string.automations_on) else stringResource(R.string.automations_off)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (canChange) {
                val toggleDescription = stringResource(R.string.automation_toggle_described, row.summary)
                Switch(
                    checked = row.enabled,
                    onCheckedChange = { onSetEnabled(row.id, it) },
                    enabled = !busy,
                    // It had no label: TalkBack announced a switch without saying what it turns on or off.
                    modifier = Modifier
                        .semantics { contentDescription = toggleDescription }
                        .testTag("automation.toggle.${row.id}")
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            TextButton(onClick = { onOpen(row.id) }, modifier = Modifier.testTag("automation.open.${row.id}")) { Text(stringResource(R.string.automations_what_it_did)) }
            if (canChange) {
                var confirmingDelete by androidx.compose.runtime.saveable.rememberSaveable(row.id) { androidx.compose.runtime.mutableStateOf(false) }
                TextButton(onClick = { confirmingDelete = true }, enabled = !busy, modifier = Modifier.testTag("automation.delete.${row.id}")) {
                    Text(stringResource(R.string.automations_delete), color = MaterialTheme.colorScheme.error)
                }
                if (confirmingDelete) {
                    com.cirava.app.core.design.component.ConfirmDialog(
                        title = stringResource(R.string.automation_delete_confirm_title),
                        body = stringResource(R.string.automation_delete_confirm_body),
                        confirmLabel = stringResource(R.string.confirm_delete),
                        onConfirm = { onDelete(row.id) },
                        onDismiss = { confirmingDelete = false },
                        tag = "automation.delete"
                    )
                }
            }
        }
    }
}

/**
 * What one rule actually did. The interesting rows are the ones where nothing happened, which is why
 * this screen exists at all.
 */
@Composable
fun AutomationHistoryScreen(
    state: AutomationHistoryState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg).padding(bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text(stringResource(R.string.automations_back)) }
                Text(AutomationCopy.HISTORY_TITLE.resolve(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            }

            when (state) {
                AutomationHistoryState.Loading -> Text(stringResource(R.string.automations_checking), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AutomationHistoryState.Offline -> DegradedBanner(message = AutomationCopy.OFFLINE_HEADLINE.resolve(), detail = AutomationCopy.OFFLINE_DETAIL.resolve())
                is AutomationHistoryState.Failed -> DegradedBanner(message = stringResource(R.string.automations_something_went_wrong), detail = state.message.resolve())
                is AutomationHistoryState.Content -> {
                    if (state.summary.isNotBlank()) {
                        Text(state.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("automationHistory.summary"))
                        HorizontalDivider()
                    }
                    if (state.runs.isEmpty()) {
                        Text(
                            AutomationCopy.HISTORY_EMPTY.resolve(), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().testTag("automationHistory.empty")
                        )
                    }
                    state.runs.forEach { run ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                AutomationCopy.outcome(run).resolve(),
                                style = MaterialTheme.typography.bodyMedium,
                                // A denial is the row somebody is looking for, so it is the one row
                                // that is emphasised — and it says so in words, not only in colour.
                                color = if (AutomationCopy.isNotable(run)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                            )
                            Text(run.at.toString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    // Said plainly: somebody looking for last month would otherwise conclude it never
                    // happened.
                    Text(AutomationCopy.HISTORY_RETENTION.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
