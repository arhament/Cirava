package com.cirava.app.features.planner

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.planner.GatheringView
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * The circle's month, and the day it is showing (docs/adr/0044).
 *
 * Kept deliberately plain: a dot for "something is on", not a wall of text. A dense
 * calendar is unreadable on a phone, and the agenda underneath is where the detail lives.
 * The selected day and today are distinguished by shape and a label as well as colour, so
 * neither depends on colour alone.
 */
@Composable
fun CalendarScreen(
    ui: PlannerUi,
    readerZone: ZoneId,
    onMonth: (LocalDate) -> Unit,
    onOpenGathering: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Null when this build cannot create one. Any active member can (docs/adr/0046). */
    onNewGathering: (() -> Unit)? = null,
    today: LocalDate = LocalDate.now(readerZone)
) {
    // The day just planned, when the planner was asked to show it; otherwise today in today's month.
    var selected by remember(ui.month, ui.focus) {
        mutableStateOf(
            ui.focus?.takeIf { YearMonth.from(it) == YearMonth.from(ui.month) }
                ?: if (YearMonth.from(ui.month) == YearMonth.from(today)) today else ui.month
        )
    }
    val month = YearMonth.from(ui.month)

    // Every occurrence in the month, keyed by its local day, so a recurring gathering marks
    // each day it actually falls on rather than only the day its series began.
    val byDay: Map<LocalDate, List<Pair<GatheringView, Instant>>> = remember(ui.calendar, readerZone) {
        CalendarDays.group(ui.calendar, readerZone)
    }

    // Scrolls as a whole: in landscape the month grid fills the height, and the day's gatherings under
    // it were cut off with no way to reach them (found on the phone).
    Column(modifier = modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()).testTag("planner.calendar")) {
        Row(
            Modifier.fillMaxWidth().padding(CiravaSpacing.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { onMonth(ui.month.minusMonths(1)) }, modifier = Modifier.testTag("calendar.previous")) {
                Text(stringResource(R.string.calendar_previous))
            }
            Text(
                PlannerCopy.monthOf(ui.month),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("calendar.month")
            )
            TextButton(onClick = { onMonth(ui.month.plusMonths(1)) }, modifier = Modifier.testTag("calendar.next")) {
                Text(stringResource(R.string.calendar_next))
            }
        }
        // Any active member can plan something, so the control is here rather than behind a role
        // check: `CreateGathering` has been Allowed(ActiveMembership) since Phase 15, and what was
        // missing until now was a way to do it (docs/adr/0046).
        onNewGathering?.let { create ->
            TextButton(onClick = create, modifier = Modifier.padding(horizontal = CiravaSpacing.sm).testTag("calendar.newGathering")) {
                Text(PlannerVenueCopy.CREATE_TITLE.resolve())
            }
        }

        // Read through the composition local rather than `Locale.getDefault()`. The static default is
        // captured once and never recomposed, so a person who changes their language sees the old
        // weekday initials until the process restarts — which for a calendar is exactly the part that
        // looks broken.
        val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
        Row(Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.sm)) {
            for (day in DayOfWeek.entries) {
                Text(
                    day.getDisplayName(TextStyle.NARROW, locale),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        val first = month.atDay(1)
        val blanks = first.dayOfWeek.value - 1
        val cells = blanks + month.lengthOfMonth()
        val rows = (cells + 6) / 7

        for (row in 0 until rows) {
            Row(Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.sm)) {
                for (column in 0 until 7) {
                    val index = row * 7 + column
                    val dayOfMonth = index - blanks + 1
                    if (dayOfMonth < 1 || dayOfMonth > month.lengthOfMonth()) {
                        Box(Modifier.weight(1f).aspectRatio(1f))
                    } else {
                        val date = month.atDay(dayOfMonth)
                        DayCell(
                            date = date,
                            isToday = date == today,
                            isSelected = date == selected,
                            hasSomething = byDay[date]?.isNotEmpty() == true,
                            onClick = { selected = date },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        HorizontalDivider(Modifier.padding(vertical = CiravaSpacing.sm))

        val agenda = byDay[selected].orEmpty().sortedBy { it.second }
        Text(
            PlannerCopy.dayOf(selected),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = CiravaSpacing.md).testTag("calendar.selected")
        )
        if (agenda.isEmpty()) {
            Text(
                stringResource(R.string.calendar_nothing_planned),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(CiravaSpacing.md).testTag("calendar.empty")
            )
        } else {
            Column(
                Modifier.fillMaxWidth().padding(CiravaSpacing.md),
                verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
            ) {
                agenda.forEach { (view, start) ->
                    Surface(
                        tonalElevation = CiravaElevation.raised,
                        shape = MaterialTheme.shapes.medium,
                        onClick = { onOpenGathering(view.gathering.id.value) },
                        modifier = Modifier.fillMaxWidth().testTag("calendar.item.${view.gathering.id.value}")
                    ) {
                        Column(Modifier.padding(CiravaSpacing.md)) {
                            Text(view.gathering.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                PlannerCopy.whenIs(view.gathering.window, start).resolve(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    date: LocalDate,
    isToday: Boolean,
    isSelected: Boolean,
    hasSomething: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Shape carries the meaning as well as colour: selected is filled, today is outlined.
    val description = buildString {
        append(date.dayOfMonth)
        if (isToday) append(stringResource(R.string.calendar_today))
        if (isSelected) append(stringResource(R.string.calendar_selected))
        if (hasSomething) append(stringResource(R.string.calendar_has_plans))
    }
    Box(
        modifier
            .aspectRatio(1f)
            .padding(2.dp)
            .clip(CircleShape)
            .then(
                when {
                    isSelected -> Modifier.background(MaterialTheme.colorScheme.primary)
                    isToday -> Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                    else -> Modifier
                }
            )
            .clickable(onClick = onClick)
            .semantics { contentDescription = description }
            .testTag("calendar.day.${date.dayOfMonth}"),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
            )
            if (hasSomething) {
                Box(
                    Modifier
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary)
                )
            }
        }
    }
}

/** Which day each gathering is drawn on: every occurrence, on its own local date in the reader's zone. */
object CalendarDays {
    fun group(calendar: List<GatheringView>, readerZone: ZoneId): Map<LocalDate, List<Pair<GatheringView, Instant>>> =
        calendar.flatMap { view ->
            val starts = view.occurrences.ifEmpty { listOf(view.gathering.window.startsAt) }
            starts.map { view to it }
        }.filterNot { it.first.gathering.isCancelled }
            .groupBy { it.second.atZone(readerZone).toLocalDate() }
}
