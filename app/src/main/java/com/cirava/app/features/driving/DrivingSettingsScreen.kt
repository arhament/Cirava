package com.cirava.app.features.driving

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
            com.cirava.app.core.design.component.BackLink("Driving", onClick = onBack)
            Text("Driving settings", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            Text("Share driving state with", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            val current = state.share?.circleId
            ChoiceRow("Private", selected = current == null) { onShareWith(null) }
            state.circles.forEach { circle ->
                ChoiceRow(circle.displayName, selected = current == circle.id) { onShareWith(circle.id) }
            }
            Text(
                "Whether you're in driving mode — never where you are. The active members of the circle you choose can see it, whatever their role; " +
                    "your position stays behind location sharing. Right now nobody else's phone can be told (no remote delivery yet).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(value = state.preferences.distractionAwareness, role = Role.Switch, onValueChange = onDistractionAwareness)
                    .semantics(mergeDescendants = true) { contentDescription = "Phone use awareness, ${if (state.preferences.distractionAwareness) "on" else "off"}" }
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Phone use awareness", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "Count how often the screen turns on, and how often Cirava is opened, while driving mode is on. Counts only — never what was on the screen.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.preferences.distractionAwareness, onCheckedChange = null)
            }

            HorizontalDivider()
            Text("How this works", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Explanation("Driving mode starts only when you start it. Cirava never decides you are driving on its own.")
            Explanation(DrivingCopy.OBSERVATION_LIMIT)
            Explanation("Movement is read from the phone's location fixes while this screen is open: fresh, precise and not mocked, or it isn't used for any claim about now.")
            Explanation("A session that hasn't been observed for two hours ends on its own, marked as such.")
            Explanation("Cirava keeps a summary of recent sessions for 7 days — how long, up to what kind of movement, how many interactions — and never a route, a position or a speed trace.")
            Explanation(DrivingCopy.NOT_NAVIGATION)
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
