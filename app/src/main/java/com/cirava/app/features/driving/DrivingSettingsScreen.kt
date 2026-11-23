package com.cirava.app.features.driving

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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.circle.CircleId

/**
 * Two real controls — who may see that you are driving, and whether phone use is
 * counted — and the plain rules. Notification behaviour lives with the other
 * notification switches.
 */
@Composable
fun DrivingSettingsScreen(host: DrivingHost, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state by host.settings.collectAsStateWithLifecycle()
    DrivingSettingsContent(state, onBack, host::shareWith, host::setDistractionAwareness, modifier)
}

@Composable
fun DrivingSettingsContent(
    state: DrivingSettingsState,
    onBack: () -> Unit,
    onShareWith: (CircleId?) -> Unit,
    onDistractionAwareness: (Boolean) -> Unit,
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
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.driving_settings_driving), onClick = onBack)
            Text(stringResource(R.string.driving_settings_driving_settings), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            Text(stringResource(R.string.driving_settings_share_driving_state_with), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            val current = state.share?.circleId
            ChoiceRow(stringResource(R.string.driving_settings_private), selected = current == null) { onShareWith(null) }
            state.circles.forEach { circle ->
                ChoiceRow(circle.displayName, selected = current == circle.id) { onShareWith(circle.id) }
            }
            Text(
                // "No remote delivery yet" was true before the server took driving presence; with it, the
                // chosen circle's phones do see it (found on the phone, 2026-11-23).
                stringResource(if (state.reachesOtherPhones) R.string.driving_settings_who_sees_it_synced else R.string.driving_settings_whether_you_re_in_driving_mode_never_whe),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()
            val awarenessDescription = if (state.preferences.distractionAwareness) stringResource(R.string.driving_settings_awareness_on)
                else stringResource(R.string.driving_settings_awareness_off)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(value = state.preferences.distractionAwareness, role = Role.Switch, onValueChange = onDistractionAwareness)
                    .semantics(mergeDescendants = true) { contentDescription = awarenessDescription }
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.driving_settings_phone_use_awareness), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(R.string.driving_settings_count_how_often_the_screen_turns_on_and),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.preferences.distractionAwareness, onCheckedChange = null)
            }

            HorizontalDivider()
            Text(stringResource(R.string.driving_settings_how_this_works), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Explanation(stringResource(R.string.driving_settings_driving_mode_starts_only_when_you_start))
            Explanation(DrivingCopy.OBSERVATION_LIMIT.resolve())
            Explanation(stringResource(R.string.driving_settings_movement_is_read_from_the_phone_s_locati))
            Explanation(stringResource(R.string.driving_settings_a_session_that_hasn_t_been_observed_for))
            Explanation(stringResource(R.string.driving_settings_cirava_keeps_a_summary_of_recent_session))
            Explanation(DrivingCopy.NOT_NAVIGATION.resolve())
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = CiravaSpacing.sm))
    }
}

@Composable
private fun Explanation(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
