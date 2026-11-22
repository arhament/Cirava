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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.Announcement
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * The circle's announcements (docs/adr/0044).
 *
 * Broadcast, not conversation: one author, no thread, and a deliberate end. "Dinner is at
 * 7" is true this evening and noise tomorrow, so an announcement can be given a lifetime
 * and disappears when it expires rather than accumulating.
 *
 * Kept visually quiet on purpose. These must never compete with a safety alert — a product
 * where "dinner is at 7" arrives like an emergency teaches people to ignore emergencies.
 */
@Composable
fun AnnouncementsScreen(
    ui: PlannerUi,
    now: Instant,
    readerZone: ZoneId,
    onPost: (body: String, expiresAt: Instant?) -> Unit,
    modifier: Modifier = Modifier,
    onRemove: (com.cirava.app.domain.planner.AnnouncementId) -> Unit = {}
) {
    var body by remember { mutableStateOf("") }
    var lifetime by remember { mutableStateOf(Lifetime.Today) }

    Column(modifier.fillMaxSize().testTag("planner.announcements")) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            OutlinedTextField(
                value = body,
                onValueChange = { body = it.take(com.cirava.app.domain.planner.Announcement.MAX_BODY_LENGTH) },
                label = { Text(stringResource(R.string.announcements_tell_the_circle)) },
                modifier = Modifier.fillMaxWidth().testTag("announcement.input")
            )
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                Lifetime.entries.forEach { option ->
                    FilterChip(
                        selected = lifetime == option,
                        onClick = { lifetime = option },
                        label = { Text(stringResource(option.label)) },
                        modifier = Modifier.testTag("announcement.lifetime.${option.name}")
                    )
                }
            }
            Button(
                onClick = {
                    if (body.isNotBlank()) {
                        onPost(body, lifetime.expiry(now))
                        body = ""
                    }
                },
                modifier = Modifier.testTag("announcement.post")
            ) { Text(stringResource(R.string.announcements_post)) }
        }

        val live = ui.announcements.filter { it.isVisibleAt(now) }
        if (live.isEmpty()) {
            EmptyState(
                title = stringResource(R.string.announcements_nothing_announced),
                description = stringResource(R.string.announcements_short_notices_for_the_circle_dinner_is_a),
                modifier = Modifier.testTag("announcements.empty")
            )
            return@Column
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            items(live, key = { it.id.value }) { a ->
                // The author takes theirs down; an owner or admin may take down anybody's.
                AnnouncementLine(a, readerZone, canRemove = a.author == ui.me || ui.canManage, onRemove = onRemove)
            }
        }
    }
}

@Composable
private fun AnnouncementLine(announcement: Announcement, readerZone: ZoneId, canRemove: Boolean, onRemove: (com.cirava.app.domain.planner.AnnouncementId) -> Unit) {
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("announcement.${announcement.id.value}")
    ) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(announcement.body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                PlannerCopy.dateAndTimeOf(announcement.postedAt, readerZone),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (canRemove) {
                androidx.compose.material3.TextButton(onClick = { onRemove(announcement.id) }, modifier = Modifier.testTag("announcement.remove.${announcement.id.value}")) {
                    Text(stringResource(R.string.planner_take_down))
                }
            }
        }
    }
}

/** How long a notice stays true. Chosen up front, because most of them stop being true. */
private enum class Lifetime(@androidx.annotation.StringRes val label: Int, val duration: Duration?) {
    Today(R.string.announcements_lifetime_today, Duration.ofHours(24)),
    ThisWeek(R.string.announcements_lifetime_this_week, Duration.ofDays(7)),
    UntilRemoved(R.string.announcements_lifetime_until_removed, null);

    fun expiry(now: Instant): Instant? = duration?.let { now.plus(it) }
}
