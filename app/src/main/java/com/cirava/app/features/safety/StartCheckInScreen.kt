package com.cirava.app.features.safety

import androidx.compose.ui.res.pluralStringResource
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionKind
import java.time.Duration

/**
 * "Check on me if I haven't confirmed by then." Every choice is explicit: who, how
 * long, what kind, an optional note. Nothing starts until the last button.
 */
@Composable
fun StartCheckInScreen(
    host: SafetyHost,
    onStarted: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val settings by host.settings.collectAsStateWithLifecycle()
    StartCheckInContent(
        audiences = settings.audiences,
        preferences = settings.preferences,
        places = settings.places,
        onStart = { audience, kind, note, duration, arriveAt ->
            host.start(audience, kind, note, duration, arriveAt)
            onStarted()
        },
        onCancel = onCancel,
        remoteDeliveryAvailable = host.remoteDeliveryAvailable,
        modifier = modifier
    )
}

@Composable
fun StartCheckInContent(
    audiences: List<AudienceOption>,
    /** Whether Cirava can actually carry an alert to another phone (docs/adr/0045). */
    remoteDeliveryAvailable: Boolean,
    preferences: SafetyPreferences,
    onStart: (CircleId, SafetySessionKind, String?, Duration, PlaceId?) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    /** Saved places that can end the check-in on arrival. Empty hides the choice. */
    places: List<ArrivalPlace> = emptyList()
) {
    // The person's choice outlives the list it was made from. Until they choose, the default
    // follows the list; once they have, it changes only if their circle disappears — then it
    // is cleared and said so, never silently swapped for another circle.
    var audience by remember { mutableStateOf<CircleId?>(null) }
    var chosenByPerson by remember { mutableStateOf(false) }
    LaunchedEffect(audiences, preferences.defaultAudience) {
        val stillListed = audience != null && audiences.any { it.circle.id == audience }
        when {
            chosenByPerson && !stillListed -> audience = null
            !chosenByPerson -> audience = (audiences.firstOrNull { it.circle.id == preferences.defaultAudience } ?: audiences.firstOrNull())?.circle?.id
        }
    }
    val choiceGone = chosenByPerson && audience == null
    var duration by remember { mutableStateOf(preferences.defaultDuration) }
    var journey by remember { mutableStateOf(false) }
    var label by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var note by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var arriveAt by remember { mutableStateOf<PlaceId?>(null) }
    // A place deleted while the form is open is not silently kept: its id would watch nothing.
    LaunchedEffect(places) { if (arriveAt != null && places.none { it.id == arriveAt }) arriveAt = null }

    val labelValid = !journey || (label.isNotBlank() && label.length <= SafetySession.MAX_LABEL_LENGTH)
    val noteValid = note.length <= SafetySession.MAX_NOTE_LENGTH
    val canStart = audience != null && labelValid && noteValid

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.start_check_in_safety), onClick = onCancel)
            Text(stringResource(R.string.start_check_in_start_a_check_in), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.start_check_in_if_you_haven_t_confirmed_you_re_okay_by),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(stringResource(R.string.start_check_in_who_should_be_waiting), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            if (choiceGone) {
                Text(
                    stringResource(R.string.start_check_in_the_circle_you_chose_is_no_longer_availa),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            audiences.forEach { option ->
                val optionDescription = pluralStringResource(R.plurals.start_check_in_circle_other_members, option.otherMembers, option.circle.displayName, option.otherMembers)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(selected = audience == option.circle.id, role = Role.RadioButton, onClick = { audience = option.circle.id; chosenByPerson = true })
                        .semantics { contentDescription = optionDescription }
                ) {
                    RadioButton(selected = audience == option.circle.id, onClick = null)
                    Column(modifier = Modifier.padding(start = CiravaSpacing.sm)) {
                        Text(option.circle.displayName, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            if (option.otherMembers == 0) stringResource(R.string.start_check_in_nobody_else_is_in_this_circle_yet) else "${option.otherMembers} other ${if (option.otherMembers == 1) "member" else "members"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Text(stringResource(R.string.start_check_in_how_long), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                SafetyPreferences.DURATION_CHOICES.forEach { choice ->
                    FilterChip(
                        selected = duration == choice,
                        onClick = { duration = choice },
                        label = { Text(SafetyCopy.duration(choice).resolve()) }
                    )
                }
            }

            Text(stringResource(R.string.start_check_in_what_kind), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                FilterChip(selected = !journey, onClick = { journey = false }, label = { Text(stringResource(R.string.start_check_in_check_in)) })
                FilterChip(selected = journey, onClick = { journey = true }, label = { Text(stringResource(R.string.start_check_in_heading_somewhere)) })
            }
            if (journey) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(R.string.start_check_in_where_to_a_word_or_two)) },
                    supportingText = { Text(stringResource(R.string.start_check_in_a_label_for_your_circle_to_read_not_a_pl)) },
                    isError = !labelValid && label.isNotEmpty(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (places.isNotEmpty()) {
                Text(stringResource(R.string.start_check_in_end_it_when_i_arrive_optional), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.start_check_in_your_phone_notices_when_you_reach_the_pl),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    FilterChip(selected = arriveAt == null, onClick = { arriveAt = null }, label = { Text(stringResource(R.string.start_check_in_no)) })
                    places.forEach { place ->
                        FilterChip(selected = arriveAt == place.id, onClick = { arriveAt = place.id }, label = { Text(place.name) })
                    }
                }
            }

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text(stringResource(R.string.start_check_in_note_optional)) },
                // It used to say "Stays on this phone", which stopped being true when Phase 16 began
                // sending the session to the server: the note goes with it, and the circle reads it.
                supportingText = { Text(stringResource(R.string.start_check_in_note_counter, note.length, SafetySession.MAX_NOTE_LENGTH)) },
                isError = !noteValid,
                modifier = Modifier.fillMaxWidth()
            )

            SafetyCopy.remoteLimitation(remoteDeliveryAvailable)?.let {
                    Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

            Button(
                onClick = {
                    val kind = if (journey) SafetySessionKind.Journey(label.trim()) else SafetySessionKind.CheckIn
                    onStart(audience!!, kind, note.takeIf { it.isNotBlank() }, duration, arriveAt)
                },
                enabled = canStart,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.start_check_in_start_check_in)) }
            Text(
                stringResource(R.string.start_check_in_check_on_me_in, SafetyCopy.duration(duration).resolve()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
