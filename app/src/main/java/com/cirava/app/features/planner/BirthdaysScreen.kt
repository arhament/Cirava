package com.cirava.app.features.planner

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdaySubject
import java.time.LocalDate

/**
 * The circle's birthdays (docs/adr/0044).
 *
 * Typed in, never imported. Cirava does not ask for the contacts permission to hold a
 * handful of dates somebody could enter in thirty seconds — reading an entire address
 * book to save that typing is exactly the trade this product refuses.
 */
@Composable
fun BirthdaysScreen(
    ui: PlannerUi,
    today: LocalDate,
    onAdd: (name: String, month: Int, day: Int, year: Int?) -> Unit,
    modifier: Modifier = Modifier,
    onRemove: (com.cirava.app.domain.planner.BirthdayId) -> Unit = {}
) {
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var day by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var month by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var year by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val checked = BirthdayInput.check(name, day, month, year, today)
    val numbers = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)

    Column(modifier.fillMaxSize().testTag("planner.birthdays")) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.birthdays_whose_birthday)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("birthday.name")
            )
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                OutlinedTextField(
                    value = day, onValueChange = { day = it.filter(Char::isDigit).take(2) },
                    label = { Text(stringResource(R.string.birthdays_day)) }, singleLine = true, keyboardOptions = numbers,
                    modifier = Modifier.weight(1f).testTag("birthday.day")
                )
                OutlinedTextField(
                    value = month, onValueChange = { month = it.filter(Char::isDigit).take(2) },
                    label = { Text(stringResource(R.string.birthdays_month)) }, singleLine = true, keyboardOptions = numbers,
                    modifier = Modifier.weight(1f).testTag("birthday.month")
                )
                OutlinedTextField(
                    // Optional, because knowing someone's birthday does not require knowing their age.
                    value = year, onValueChange = { year = it.filter(Char::isDigit).take(4) },
                    // "Year (optional)" wrapped onto two lines at a phone's width and made this box taller than
                    // the two beside it (seen on the phone): the label says what it is, the hint says it is optional.
                    label = { Text(stringResource(R.string.birthdays_year)) },
                    placeholder = { Text(stringResource(R.string.birthdays_optional)) },
                    singleLine = true, keyboardOptions = numbers,
                    modifier = Modifier.weight(1.2f).testTag("birthday.year")
                )
            }
            (checked as? BirthdayInput.Result.Invalid)?.let {
                Text(it.reason.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("birthday.invalid"))
            }
            Button(
                onClick = {
                    val ok = (checked as? BirthdayInput.Result.Ok)?.value ?: return@Button
                    onAdd(ok.name, ok.month, ok.day, ok.year)
                    name = ""; day = ""; month = ""; year = ""
                },
                enabled = checked is BirthdayInput.Result.Ok && ui.selected != null,
                modifier = Modifier.testTag("birthday.add")
            ) { Text(stringResource(R.string.birthdays_add_birthday)) }
        }

        if (ui.birthdays.isEmpty()) {
            if (ui.loading) return@Column
            EmptyState(
                title = stringResource(R.string.birthdays_no_birthdays_yet),
                description = stringResource(R.string.birthdays_add_the_ones_your_circle_wants_reminding),
                modifier = Modifier.testTag("birthdays.empty")
            )
            return@Column
        }

        // Ordered by what is next, which is the only ordering anyone wants here.
        val upcoming = ui.birthdays.sortedBy { it.nextOccurrence(today) }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            items(upcoming, key = { it.id.value }) { BirthdayLine(it, today, onRemove) }
        }
    }
}

@Composable
private fun BirthdayLine(birthday: Birthday, today: LocalDate, onRemove: (com.cirava.app.domain.planner.BirthdayId) -> Unit) {
    val who = when (val s = birthday.subject) {
        is BirthdaySubject.Person -> s.name
        // The same name everywhere else shows: their nickname here, their chosen name, or a short code.
        is BirthdaySubject.Member -> com.cirava.app.domain.identity.PersonNames.of(s.accountId)
    }
    val next = birthday.nextOccurrence(today)
    val age = birthday.turningAgeOn(today)
    Row(
        Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("birthday.${birthday.id.value}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(who, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                age?.let { stringResource(R.string.birthdays_day_turning, PlannerCopy.dayOf(next), it) } ?: PlannerCopy.dayOf(next),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (next == today) {
            Text(stringResource(R.string.birthdays_today), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        // Removing takes it off the circle's list for everyone, and the bin sits right beside the name.
        var confirming by androidx.compose.runtime.saveable.rememberSaveable(birthday.id.value) { mutableStateOf(false) }
        androidx.compose.material3.IconButton(onClick = { confirming = true }, modifier = Modifier.testTag("birthday.remove.${birthday.id.value}")) {
            androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Delete, contentDescription = stringResource(R.string.planner_remove_named, who))
        }
        if (confirming) {
            com.cirava.app.core.design.component.ConfirmDialog(
                title = stringResource(R.string.birthday_remove_confirm_title, who),
                body = stringResource(R.string.birthday_remove_confirm_body),
                confirmLabel = stringResource(R.string.planner_remove),
                onConfirm = { onRemove(birthday.id) },
                onDismiss = { confirming = false },
                tag = "birthday.remove"
            )
        }
    }
}
