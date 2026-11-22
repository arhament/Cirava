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
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.safety_settings_safety), onClick = onBack)
            Text(stringResource(R.string.safety_settings_safety_settings), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            onEmergencyContacts?.let { open ->
                OutlinedButton(onClick = open, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.safety_settings_emergency_contacts)) }
            }

            Text(stringResource(R.string.safety_settings_default_circle_for_check_ins), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            if (state.audiences.isEmpty()) {
                Text(stringResource(R.string.safety_settings_you_re_not_in_any_circle_yet), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                Text(stringResource(R.string.safety_settings_pre_selected_when_you_start_a_check_in_y), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Text(stringResource(R.string.safety_settings_default_length), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                SafetyPreferences.DURATION_CHOICES.forEach { choice ->
                    FilterChip(selected = p.defaultDuration == choice, onClick = { onDefaultDuration(choice) }, label = { Text(SafetyCopy.duration(choice).resolve()) })
                }
            }

            HorizontalDivider()
            Text(stringResource(R.string.safety_settings_how_this_works), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Explanation(stringResource(R.string.safety_settings_a_check_in_is_yours_to_start_confirm_or))
            // Rewritten in the recovery audit (R4): the old text said notes stayed on this phone and only
            // this phone noticed a missed deadline. Both stopped being true once check-ins went to the
            // server (Phase 16, and its sweep in Phase 18). Each sentence now follows the build.
            if (remoteDeliveryAvailable) {
                Explanation(stringResource(R.string.safety_settings_if_the_time_passes_without_your_confirma_2))
            } else {
                Explanation(stringResource(R.string.safety_settings_if_the_time_passes_without_your_confirma))
            }
            SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let { Explanation(it.resolve()) }
            Explanation(stringResource(R.string.safety_settings_alerts_carry_no_location_anyone_in_your))
            if (remoteDeliveryAvailable) {
                Explanation(stringResource(R.string.safety_settings_a_note_you_add_is_shared_with_the_circle))
            } else {
                Explanation(stringResource(R.string.safety_settings_notes_stay_on_this_phone_encrypted_ended))
            }
            Explanation(stringResource(R.string.safety_settings_safety_alerts_can_t_be_muted_in_cirava_s))
            Explanation(SafetyCopy.EMERGENCY_LINE.resolve())
        }
    }
}

@Composable
private fun Explanation(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
