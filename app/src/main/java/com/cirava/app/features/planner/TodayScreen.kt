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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TodayGathering
import com.cirava.app.domain.planner.TodayView
import java.time.ZoneId

/**
 * Today: the answer to "what is happening today?" in one screen (docs/adr/0044).
 *
 * Sections are short and in the order a family actually needs them — what is happening now,
 * then what is still to come, then what is overdue. Nothing here shows a full object; each
 * line is a way in to the thing itself.
 */
@Composable
fun TodayScreen(
    ui: PlannerUi,
    readerZone: ZoneId,
    onOpenGathering: (String) -> Unit,
    onToggleTask: (Task) -> Unit,
    onOpenCalendar: () -> Unit,
    modifier: Modifier = Modifier,
    /** Where the "N things to buy" chip leads. It was a chip that did nothing when tapped. */
    onOpenShopping: () -> Unit = {},
    /** Where an announcement leads: the circle's notices, where it can be read in full or taken down. */
    onOpenAnnouncements: () -> Unit = {}
) {
    if (!ui.available) {
        EmptyState(
            title = stringResource(R.string.today_planner_isn_t_available),
            description = PlannerCopy.NO_BACKEND.resolve(),
            modifier = modifier.testTag("planner.unavailable")
        )
        return
    }
    if (ui.circles.isEmpty()) {
        EmptyState(
            title = PlannerCopy.NO_CIRCLE_TITLE.resolve(),
            description = PlannerCopy.NO_CIRCLE_BODY.resolve(),
            modifier = modifier.testTag("planner.nocircle")
        )
        return
    }

    val today = ui.today
    Column(modifier = modifier.fillMaxSize()) {
        // Loading, a refusal and the circle chooser are the frame's (PlannerFrame), shared by every
        // planner screen. Today used to draw its own copies: a second progress bar, a second message,
        // and a second row of circle chips whose taps did nothing at all.
        PlannerCopy.sync(ui.sync)?.resolve()?.let {
            // Said out loud, never implied: a change still in the app's hands does not look saved.
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = CiravaSpacing.md).testTag("planner.sync")
            )
        }
        // Not read yet is not the same as nothing happening: while the first read is in flight the
        // frame shows progress, and "Nothing on today" would be a guess presented as an answer.
        if (today == null && ui.loading) return@Column
        // A read that failed is said by the frame; an empty-day message under it would be a guess.
        if ((today == null || today.isEmpty) && ui.loadProblem != null) return@Column
        if (today == null || today.isEmpty) {
            EmptyState(
                title = PlannerCopy.EMPTY_TODAY_TITLE.resolve(),
                description = PlannerCopy.EMPTY_TODAY_BODY.resolve(),
                actionLabel = stringResource(R.string.today_open_the_calendar),
                onAction = onOpenCalendar,
                modifier = Modifier.testTag("planner.today.empty")
            )
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag("planner.today"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            item {
                Text(
                    PlannerCopy.dayOf(today.date),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("planner.today.date")
                )
            }

            section(R.string.today_happening_now, today.happeningNow, readerZone, onOpenGathering, "planner.now", ui.me)
            section(R.string.today_later_today, today.laterToday, readerZone, onOpenGathering, "planner.later", ui.me)
            section(R.string.today_tomorrow, today.tomorrow, readerZone, onOpenGathering, "planner.tomorrow", ui.me)

            if (today.overdue.isNotEmpty()) {
                item { SectionHeading(stringResource(R.string.today_overdue), "planner.overdue") }
                items(today.overdue, key = { it.id.value }) { TaskRow(it, onToggleTask, overdue = true) }
            }
            if (today.dueToday.isNotEmpty()) {
                item { SectionHeading(stringResource(R.string.today_due_today), "planner.due") }
                items(today.dueToday, key = { it.id.value }) { TaskRow(it, onToggleTask, overdue = false) }
            }
            if (today.birthdays.isNotEmpty()) {
                item { SectionHeading(stringResource(R.string.today_birthdays), "planner.birthdays") }
                items(today.birthdays, key = { it.id.value }) { BirthdayRow(it) }
            }
            if (today.announcements.isNotEmpty()) {
                item { SectionHeading(stringResource(R.string.today_announcements), "planner.announcements") }
                items(today.announcements, key = { it.id.value }) { AnnouncementRow(it, onOpenAnnouncements) }
            }
            if (today.unfinishedShopping > 0) {
                item {
                    AssistChip(
                        onClick = onOpenShopping,
                        label = { Text(PlannerCopy.shopping(today.unfinishedShopping).resolve()) },
                        modifier = Modifier.testTag("planner.shopping")
                    )
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(
    @androidx.annotation.StringRes heading: Int,
    lines: List<TodayGathering>,
    readerZone: ZoneId,
    onOpen: (String) -> Unit,
    tag: String,
    me: com.cirava.app.domain.identity.AccountId? = null
) {
    if (lines.isEmpty()) return
    item { SectionHeading(stringResource(heading), tag) }
    items(lines, key = { it.gathering.id.value + it.startsAt }) { GatheringRow(it, readerZone, onOpen, me) }
}

@Composable
private fun SectionHeading(text: String, tag: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = CiravaSpacing.sm).testTag(tag)
    )
}

@Composable
private fun GatheringRow(line: TodayGathering, readerZone: ZoneId, onOpen: (String) -> Unit, me: com.cirava.app.domain.identity.AccountId? = null) {
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        onClick = { onOpen(line.gathering.id.value) },
        modifier = Modifier.fillMaxWidth().testTag("planner.gathering.${line.gathering.id.value}")
    ) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(line.gathering.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                PlannerCopy.whenIs(line.gathering.window, line.startsAt).resolve(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            // A gathering arranged in another zone says so, rather than looking like a mistake.
            PlannerCopy.zoneNote(line.gathering.window, readerZone)?.resolve()?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            line.gathering.venue?.let {
                Text(it.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                // The host is "hosting", not "not invited" (found on the phone).
                stringResource(
                    R.string.planner_pair,
                    if (me != null && line.gathering.host == me) stringResource(R.string.planner_copy_hosting) else PlannerCopy.rsvp(line.myRsvp).resolve(),
                    PlannerCopy.summary(line.summary).resolve()
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TaskRow(task: Task, onToggle: (Task) -> Unit, overdue: Boolean) {
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        onClick = { onToggle(task) },
        modifier = Modifier.fillMaxWidth().testTag("planner.task.${task.id.value}")
    ) {
        Row(
            Modifier.padding(CiravaSpacing.md).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(task.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                if (overdue) {
                    // Stated in words as well as colour, so it is not carried by colour alone.
                    val overdueDescription = stringResource(R.string.today_overdue)
                    Text(
                        stringResource(R.string.today_overdue),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { contentDescription = overdueDescription }
                    )
                }
            }
        }
    }
}

@Composable
private fun BirthdayRow(birthday: Birthday) {
    val who = when (val s = birthday.subject) {
        is BirthdaySubject.Person -> s.name
        is BirthdaySubject.Member -> stringResource(R.string.today_someone_in_your_circle)
    }
    Text(
        who,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(vertical = CiravaSpacing.xs).testTag("planner.birthday.${birthday.id.value}")
    )
}

@Composable
private fun AnnouncementRow(announcement: Announcement, onOpen: () -> Unit) {
    Surface(
        onClick = onOpen,
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("planner.announcement.${announcement.id.value}")
    ) {
        Text(
            announcement.body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(CiravaSpacing.md)
        )
    }
}
