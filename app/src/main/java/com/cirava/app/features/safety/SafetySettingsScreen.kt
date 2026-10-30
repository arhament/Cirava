package com.cirava.app.features.safety

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.safety.SafetyPreferences
import java.time.Duration

/**
 * Two defaults with real behaviour (pre-filled on the start screen) and the plain
 * explanations a person should read before relying on any of this.
 */
@Composable
fun SafetySettingsScreen(host: SafetyHost, onBack: () -> Unit, modifier: Modifier = Modifier, onEmergencyContacts: (() -> Unit)? = null) {
    val state by host.settings.collectAsStateWithLifecycle()
    SafetySettingsContent(
        state = state,
        onBack = onBack,
        onDefaultAudience = host::setDefaultAudience,
        onDefaultDuration = host::setDefaultDuration,
        remoteDeliveryAvailable = host.remoteDeliveryAvailable,
        onEmergencyContacts = onEmergencyContacts,
        modifier = modifier
    )
}

@Composable
fun SafetySettingsContent(
    /** Whether Cirava can actually carry an alert to another phone (docs/adr/0045). */
    remoteDeliveryAvailable: Boolean,
    state: SafetySettingsState,
    onBack: () -> Unit,
    onDefaultAudience: (CircleId?) -> Unit,
    onDefaultDuration: (Duration) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the emergency-contact list. Null hides the entry (tests, builds without the screen). */
    onEmergencyContacts: (() -> Unit)? = null
) {
    val p = state.preferences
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
            Text("Safety settings", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            onEmergencyContacts?.let { open ->
                OutlinedButton(onClick = open, modifier = Modifier.fillMaxWidth()) { Text("Emergency contacts") }
            }

            Text("Default circle for check-ins", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            if (state.audiences.isEmpty()) {
                Text("You're not in any circle yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                state.audiences.forEach { option ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = p.defaultAudience == option.circle.id, role = Role.RadioButton, onClick = { onDefaultAudience(option.circle.id) })
                    ) {
                        RadioButton(selected = p.defaultAudience == option.circle.id, onClick = null)
                        Text(option.circle.displayName, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = CiravaSpacing.sm))
                    }
                }
                Text("Pre-selected when you start a check-in. You can always pick another.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Text("Default length", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                SafetyPreferences.DURATION_CHOICES.forEach { choice ->
                    FilterChip(selected = p.defaultDuration == choice, onClick = { onDefaultDuration(choice) }, label = { Text(SafetyCopy.duration(choice)) })
                }
            }

            HorizontalDivider()
            Text("How this works", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Explanation("A check-in is yours to start, confirm or cancel. Nobody can start one for you, and no one's role in a circle changes that.")
            // Rewritten in the recovery audit (R4): the old text said notes stayed on this phone and only
            // this phone noticed a missed deadline. Both stopped being true once check-ins went to the
            // server (Phase 16, and its sweep in Phase 18). Each sentence now follows the build.
            if (remoteDeliveryAvailable) {
                Explanation("If the time passes without your confirmation, Cirava's server notices and raises an alert for the circle you chose — even if this phone is off or out of battery.")
            } else {
                Explanation("If the time passes without your confirmation, this phone records it and raises an alert for the circle you chose — the moment Cirava next notices: while a safety screen is open, when the app comes to the front, or when it is next opened.")
            }
            SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let { Explanation(it) }
            Explanation("Alerts carry no location. Anyone in your circle sees where you are only through location sharing you have turned on, on the map.")
            if (remoteDeliveryAvailable) {
                Explanation("A note you add is shared with the circle you chose. Cirava's server removes ended check-ins and resolved alerts after 3 days; this phone keeps its own encrypted copy for 7 days.")
            } else {
                Explanation("Notes stay on this phone, encrypted. Ended check-ins and resolved alerts are kept for 7 days, then removed.")
            }
            Explanation("Safety alerts can't be muted in Cirava's notification settings; routine check-in activity can. Android's own channel settings still apply.")
            Explanation(SafetyCopy.EMERGENCY_LINE)
        }
    }
}

@Composable
private fun Explanation(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
