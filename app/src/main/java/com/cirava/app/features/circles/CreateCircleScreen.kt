package com.cirava.app.features.circles

import com.cirava.app.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.tooling.preview.Preview
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Duration
import java.time.Instant

/**
 * The fork happens here: ongoing relationship, or a specific occasion. A temporary
 * circle is created with its end already decided, never as a permanent one that
 * someone remembers to close later.
 */
@Composable
fun CreateCircleScreen(
    now: Instant,
    onCreate: (displayName: String, kind: CircleKind) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var name by rememberSaveable { mutableStateOf("") }
    var temporary by rememberSaveable { mutableStateOf(false) }
    var durationIndex by rememberSaveable { mutableIntStateOf(1) }
    val nameValid = name.isNotBlank() && name.trim().length <= Circle.MAX_NAME_LENGTH

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Text(stringResource(R.string.create_circle_new_circle), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.create_circle_name)) },
                singleLine = true,
                isError = name.isNotEmpty() && !nameValid,
                supportingText = {
                    if (name.trim().length > Circle.MAX_NAME_LENGTH) Text(pluralStringResource(R.plurals.create_circle_keep_it_under, Circle.MAX_NAME_LENGTH, Circle.MAX_NAME_LENGTH))
                },
                modifier = Modifier.fillMaxWidth()
            )

            Text(stringResource(R.string.create_circle_is_this_ongoing_or_for_a_specific_occasi), style = MaterialTheme.typography.titleMedium)
            Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                KindOption(
                    selected = !temporary,
                    title = stringResource(R.string.create_circle_ongoing),
                    body = stringResource(R.string.create_circle_family_a_household_close_friends_it_stay),
                    onClick = { temporary = false }
                )
                KindOption(
                    selected = temporary,
                    title = stringResource(R.string.create_circle_for_an_occasion),
                    body = stringResource(R.string.create_circle_a_trip_a_wedding_an_evening_it_ends_on_i),
                    onClick = { temporary = true }
                )
            }

            if (temporary) {
                Text(stringResource(R.string.create_circle_ends_after), style = MaterialTheme.typography.titleSmall)
                Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    DurationOptions.forEachIndexed { index, (label, _) ->
                        KindOption(selected = durationIndex == index, title = stringResource(label), body = null, onClick = { durationIndex = index })
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm, Alignment.End)
            ) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.create_circle_cancel)) }
                Button(
                    enabled = nameValid,
                    onClick = {
                        val kind = if (temporary) CircleKind.Temporary(now.plus(DurationOptions[durationIndex].second))
                        else CircleKind.Permanent
                        onCreate(name.trim(), kind)
                    }
                ) { Text(stringResource(R.string.create_circle_create)) }
            }
        }
    }
}

@Composable
private fun KindOption(selected: Boolean, title: String, body: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = SemanticsRole.RadioButton)
            .padding(vertical = CiravaSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        RadioButton(selected = selected, onClick = null)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (body != null) Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val DurationOptions: List<Pair<Int, Duration>> = listOf(
    R.string.create_circle_six_hours to Duration.ofHours(6),
    R.string.create_circle_one_day to Duration.ofDays(1),
    R.string.create_circle_three_days to Duration.ofDays(3),
    R.string.create_circle_one_week to Duration.ofDays(7)
)

@Preview(name = "Create · light", showBackground = true)
@Composable
private fun CreatePreview() {
    CiravaTheme { CreateCircleScreen(now = Instant.EPOCH, onCreate = { _, _ -> }, onCancel = {}) }
}
