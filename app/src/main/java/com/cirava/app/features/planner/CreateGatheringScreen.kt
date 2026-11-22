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
    today: LocalDate = LocalDate.now(zone)
) {
    var title by remember { mutableStateOf("") }
    var allDay by remember { mutableStateOf(false) }
    var date by remember { mutableStateOf(today) }
    var time by remember { mutableStateOf(LocalTime.of(19, 0)) }
    var invited by remember { mutableStateOf(setOf<String>()) }

    val dateText = remember(date) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(date) }
    val timeText = remember(time) { DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(time) }
    val blocker = PlannerVenueCopy.blocker(hasTitle = title.isNotBlank(), hasCircle = circleName != null)?.resolve()

    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg).padding(bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.create_gathering_cancel)) }
                Text(PlannerVenueCopy.CREATE_TITLE.resolve(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            circleName?.let {
                Text(stringResource(R.string.create_gathering_in_circle, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            OutlinedTextField(
                value = title,
                onValueChange = { title = it.take(Gathering.MAX_TITLE_LENGTH) },
                label = { Text(PlannerVenueCopy.CREATE_TITLE_LABEL.resolve()) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("gatheringCreate.title")
            )

            Text(PlannerVenueCopy.CREATE_WHEN.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                // Stepper buttons rather than a picker dialog: this screen has to work with TalkBack
                // and at a phone's width, and a date is read back in the content description so the
                // choice is never only visual.
                val dateDescription = stringResource(R.string.create_gathering_date_described, dateText)
                StepperButton("−", stringResource(R.string.create_gathering_earlier_day), "gatheringCreate.dateBack", enabled = date.isAfter(today)) { date = date.minusDays(1) }
                Text(
                    dateText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).semantics { contentDescription = dateDescription }.testTag("gatheringCreate.date")
                )
                StepperButton("+", stringResource(R.string.create_gathering_later_day), "gatheringCreate.dateForward") { date = date.plusDays(1) }
            }
            if (!allDay) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    val timeDescription = stringResource(R.string.create_gathering_time_described, timeText)
                    StepperButton("−", stringResource(R.string.create_gathering_half_an_hour_earlier), "gatheringCreate.timeBack") { time = time.minusMinutes(30) }
                    Text(
                        timeText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f).semantics { contentDescription = timeDescription }.testTag("gatheringCreate.time")
                    )
                    StepperButton("+", stringResource(R.string.create_gathering_half_an_hour_later), "gatheringCreate.timeForward") { time = time.plusMinutes(30) }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(PlannerVenueCopy.ALL_DAY.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Switch(checked = allDay, onCheckedChange = { allDay = it }, modifier = Modifier.testTag("gatheringCreate.allDay"))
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
                            onCheckedChange = { on -> invited = if (on) invited + id else invited - id },
                            modifier = Modifier.semantics { contentDescription = inviteDescription }
                        )
                    }
                }
            }

            blocker?.let { DegradedBanner(message = stringResource(R.string.create_gathering_not_ready_yet), detail = it, modifier = Modifier.testTag("gatheringCreate.blocker")) }

            Button(
                onClick = {
                    // An all-day gathering starts at midnight in the reader's own zone and has no
                    // end; a timed one lasts an hour unless somebody changes it later. The zone
                    // travels with the window, which is what ADR 0044 established so a gathering
                    // planned in Lahore does not drift on a server in UTC.
                    val start = if (allDay) date.atStartOfDay(zone).toInstant() else date.atTime(time).atZone(zone).toInstant()
                    val end = if (allDay) null else start.plus(DEFAULT_LENGTH)
                    onCreate(title.trim(), start, end, allDay, invited.toList())
                },
                enabled = blocker == null && !busy,
                modifier = Modifier.fillMaxWidth().testTag("gatheringCreate.save")
            ) {
                Text(PlannerVenueCopy.CREATE_SAVE.resolve())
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

/** An hour, unless the host says otherwise. Long enough to be useful, short enough to be wrong safely. */
private val DEFAULT_LENGTH: Duration = Duration.ofHours(1)
