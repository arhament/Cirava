package com.cirava.app.features.planner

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.Venue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Creating a gathering (docs/adr/0046, §8 and §13 of the phase brief).
 *
 * The audit's third finding was that this screen did not exist: `PlannerGateway.createGathering`, its
 * backend gateway, the view model method and the tests were all there, and nothing in the app reached
 * any of them. So this is the missing feature rather than integration work, and everything underneath
 * it is already built and already tested.
 *
 * **Any active member can create one.** That is not a change — `CreateGathering` has been
 * `Allowed(ActiveMembership)` since Phase 15, alongside posting an announcement. What was missing was
 * a way to do it.
 */
@Composable
fun CreateGatheringScreen(
    circleName: String?,
    /** Set once the venue picker has answered. Null until then, which is a valid gathering. */
    venue: Venue?,
    /** Members who could be invited, as (id, label). Empty when this build has no names for them. */
    invitable: List<Pair<String, String>>,
    busy: Boolean,
    onPickVenue: () -> Unit,
    onClearVenue: () -> Unit,
    onCreate: (title: String, startsAt: Instant, endsAt: Instant?, allDay: Boolean, invite: List<String>) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    /** The moment the screen treats as now: what "today" and "already passed" are measured against. */
    now: Instant = Instant.now(),
    /** Whether the clock reads 24-hour. Null follows the phone's own setting, which is what people expect. */
    is24Hour: Boolean? = null,
    /**
     * Everything typed so far, held by the view model (2026-11-23). It lived in this composable's own
     * `remember`, which is thrown away the moment the venue picker opens: somebody who named the
     * gathering and chose next Friday came back from choosing a venue to an empty name and today's
     * date — and if they did not notice, the gathering was created for today. Null keeps it here,
     * for previews and tests that have no view model.
     */
    draft: GatheringDraft? = null,
    onDraftChange: (GatheringDraft) -> Unit = {},
    /** Why the last save did not go through. The form stays as it was, so it can simply be tried again. */
    problem: String? = null
) {
    val twentyFour = is24Hour ?: com.cirava.app.core.design.component.rememberIs24HourClock()
    var held by remember { mutableStateOf(GatheringDraft()) }
    val current = draft ?: held
    // A gathering being edited keeps the zone it was planned in; its times are written in that one.
    @Suppress("NAME_SHADOWING") val zone = current.zone ?: zone
    val editing = current.editing != null
    val today = remember(now, zone) { now.atZone(zone).toLocalDate() }
    val update: (GatheringDraft) -> Unit = { next -> if (draft != null) onDraftChange(next) else held = next }
    val title = current.title
    val allDay = current.allDay
    val date = current.date ?: GatheringSchedule.initialDate(now, zone)
    val time = current.time ?: GatheringSchedule.EVENING
    val invited = current.invited
    var pickingTime by remember { mutableStateOf(false) }
    var pickingDate by remember { mutableStateOf(false) }

    val dateText = remember(date) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(date) }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val timeText = remember(time, twentyFour, locale) { GatheringSchedule.formatTime(time, twentyFour, locale) }
    val blocker = PlannerVenueCopy.blocker(
        hasTitle = title.isNotBlank(),
        hasCircle = circleName != null,
        // One that has already begun may still have its name or place corrected.
        inPast = GatheringSchedule.isPast(date, time, allDay, zone, now) && GatheringSchedule.window(date, time, allDay, zone).first != current.originalStart
    )?.resolve()

    if (pickingTime) {
        com.cirava.app.core.design.component.CiravaTimePickerDialog(
            title = stringResource(R.string.create_gathering_choose_time),
            initial = time,
            is24Hour = twentyFour,
            onConfirm = { update(current.copy(time = it)); pickingTime = false },
            onDismiss = { pickingTime = false },
            tag = "gatheringCreate"
        )
    }
    if (pickingDate) {
        GatheringDateDialog(
            initial = date,
            earliest = today,
            onConfirm = { update(current.copy(date = it)); pickingDate = false },
            onDismiss = { pickingDate = false }
        )
    }

    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg).padding(bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.create_gathering_cancel)) }
                Text((if (editing) PlannerVenueCopy.EDIT_TITLE else PlannerVenueCopy.CREATE_TITLE).resolve(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            circleName?.let {
                Text(stringResource(R.string.create_gathering_in_circle, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            OutlinedTextField(
                value = title,
                onValueChange = { update(current.copy(title = it.take(Gathering.MAX_TITLE_LENGTH))) },
                label = { Text(PlannerVenueCopy.CREATE_TITLE_LABEL.resolve()) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("gatheringCreate.title")
            )

            Text(PlannerVenueCopy.CREATE_WHEN.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                // A day either side stays one tap away; the date itself opens a calendar for anything
                // further. Each control says what it does, so the row works with TalkBack.
                val dateDescription = stringResource(R.string.create_gathering_date_described, dateText)
                StepperButton("−", stringResource(R.string.create_gathering_earlier_day), "gatheringCreate.dateBack", enabled = date.isAfter(today)) { update(current.copy(date = date.minusDays(1))) }
                androidx.compose.material3.OutlinedButton(
                    onClick = { pickingDate = true },
                    modifier = Modifier.weight(1f).semantics { contentDescription = dateDescription }.testTag("gatheringCreate.date")
                ) {
                    Text(dateText, style = MaterialTheme.typography.bodyLarge)
                }
                StepperButton("+", stringResource(R.string.create_gathering_later_day), "gatheringCreate.dateForward") { update(current.copy(date = date.plusDays(1))) }
            }
            if (!allDay) {
                // The time opens a real clock: 12-hour with an explicit AM/PM where the phone reads
                // 12-hour, 24-hour where it reads 24-hour. "7:00" alone could be either.
                val timeDescription = stringResource(R.string.create_gathering_time_described, timeText)
                androidx.compose.material3.OutlinedButton(
                    onClick = { pickingTime = true },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = timeDescription }.testTag("gatheringCreate.time")
                ) {
                    Text(timeText, style = MaterialTheme.typography.bodyLarge)
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(PlannerVenueCopy.ALL_DAY.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Switch(checked = allDay, onCheckedChange = { update(current.copy(allDay = it)) }, modifier = Modifier.testTag("gatheringCreate.allDay"))
            }

            HorizontalDivider()

            Text(PlannerVenueCopy.CREATE_WHERE.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            if (venue == null) {
                Text(PlannerVenueCopy.NO_VENUE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // Said at creation so that leaving a venue out is a choice rather than something
                // discovered later when nobody can get directions.
                Text(PlannerVenueCopy.VENUE_EXPLAINS_NAVIGATE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onPickVenue, modifier = Modifier.testTag("gatheringCreate.addVenue")) { Text(PlannerVenueCopy.ADD_VENUE.resolve()) }
            } else {
                Text(venue.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("gatheringCreate.venue"))
                venue.address?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    TextButton(onClick = onPickVenue) { Text(PlannerVenueCopy.CHANGE_VENUE.resolve()) }
                    TextButton(onClick = onClearVenue) { Text(stringResource(R.string.create_gathering_remove)) }
                }
            }

            if (invitable.isNotEmpty()) {
                HorizontalDivider()
                Text(PlannerVenueCopy.CREATE_INVITE.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                invitable.forEach { (id, label) ->
                    val inviteDescription = stringResource(R.string.create_gathering_invite_described, label)
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        Switch(
                            checked = id in invited,
                            onCheckedChange = { on -> update(current.copy(invited = if (on) invited + id else invited - id)) },
                            modifier = Modifier.semantics { contentDescription = inviteDescription }
                        )
                    }
                }
            }

            problem?.let { DegradedBanner(message = it, modifier = Modifier.testTag("gatheringCreate.problem")) }
            blocker?.let { DegradedBanner(message = stringResource(R.string.create_gathering_not_ready_yet), detail = it, modifier = Modifier.testTag("gatheringCreate.blocker")) }

            Button(
                onClick = {
                    // An all-day gathering starts at midnight in the reader's own zone and has no
                    // end; a timed one lasts an hour unless somebody changes it later. The zone
                    // travels with the window, which is what ADR 0044 established so a gathering
                    // planned in Lahore does not drift on a server in UTC.
                    val (start, end) = GatheringSchedule.window(date, time, allDay, zone, current.length ?: GatheringSchedule.DEFAULT_LENGTH)
                    onCreate(title.trim(), start, end, allDay, invited.toList())
                },
                enabled = blocker == null && !busy,
                modifier = Modifier.fillMaxWidth().testTag("gatheringCreate.save")
            ) {
                Text(if (busy) stringResource(R.string.planner_copy_sync_saving) else (if (editing) PlannerVenueCopy.EDIT_SAVE else PlannerVenueCopy.CREATE_SAVE).resolve())
            }
        }
    }
}

/**
 * One stepper control.
 *
 * A bare "−" is not a label anybody can act on with TalkBack, so each one carries what it does; the
 * glyph stays because it is what makes the row readable at a glance.
 */
@Composable
private fun StepperButton(glyph: String, description: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = description }.testTag(tag)
    ) {
        Text(glyph)
    }
}

/** A calendar for dates further off than a tap or two. Days before today cannot be chosen. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun GatheringDateDialog(initial: LocalDate, earliest: LocalDate, onConfirm: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val first = GatheringSchedule.toPickerMillis(earliest)
    val state = androidx.compose.material3.rememberDatePickerState(
        initialSelectedDateMillis = GatheringSchedule.toPickerMillis(initial),
        selectableDates = object : androidx.compose.material3.SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= first
            override fun isSelectableYear(year: Int) = year >= earliest.year
        }
    )
    androidx.compose.material3.DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { state.selectedDateMillis?.let { onConfirm(GatheringSchedule.fromPickerMillis(it)) } ?: onDismiss() },
                modifier = Modifier.testTag("gatheringCreate.dateConfirm")
            ) { Text(stringResource(R.string.create_gathering_set)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.create_gathering_cancel)) } }
    ) {
        androidx.compose.material3.DatePicker(state = state)
    }
}
