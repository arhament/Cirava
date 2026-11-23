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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.identity.PersonNames
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import kotlinx.coroutines.delay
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
 *
 * Completed 2026-11-23. It could post and list, and nothing else held: the box was emptied before
 * the server had answered (a refused notice was simply lost), Post accepted a tap with no circle,
 * a notice that expired while the screen was open stayed up, nobody could tell who had posted a
 * notice or until when it would stand, and one tap took a notice down for the whole circle. Every
 * member is now also told a notice was posted (PlannerNotificationSync); loading, failure and the
 * planner being unavailable are the frame's (PlannerFrame).
 */
@Composable
fun AnnouncementsScreen(
    ui: PlannerUi,
    now: Instant,
    readerZone: ZoneId,
    /** Posts; [onSettled] answers true once the notice is sent or safely queued, false if it was refused. */
    onPost: (body: String, expiresAt: Instant?, onSettled: (Boolean) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    onRemove: (AnnouncementId) -> Unit = {}
) {
    var body by rememberSaveable { mutableStateOf("") }
    var lifetime by rememberSaveable { mutableStateOf(AnnouncementLifetime.Today) }
    var posting by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<Announcement?>(null) }
    // The clock moves while the screen is open, so a notice whose time is up goes without a refresh.
    val current by produceState(now, now) {
        while (true) {
            delay(TICK_MILLIS)
            value = value.plusMillis(TICK_MILLIS)
        }
    }

    confirming?.let { a ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(R.string.announcements_take_down_title)) },
            text = { Text(stringResource(R.string.announcements_take_down_body)) },
            confirmButton = {
                TextButton(onClick = { onRemove(a.id); confirming = null }, modifier = Modifier.testTag("announcement.remove.confirm")) {
                    Text(stringResource(R.string.planner_take_down))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.action_cancel)) } }
        )
    }

    Column(modifier.fillMaxSize().testTag("planner.announcements")) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            OutlinedTextField(
                value = body,
                onValueChange = { body = it.take(Announcement.MAX_BODY_LENGTH) },
                label = { Text(stringResource(R.string.announcements_tell_the_circle)) },
                supportingText = {
                    Text(
                        stringResource(R.string.announcements_length, body.length, Announcement.MAX_BODY_LENGTH),
                        modifier = Modifier.testTag("announcement.length")
                    )
                },
                enabled = !posting,
                modifier = Modifier.fillMaxWidth().testTag("announcement.input")
            )
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                AnnouncementLifetime.entries.forEach { option ->
                    FilterChip(
                        selected = lifetime == option,
                        onClick = { lifetime = option },
                        label = { Text(stringResource(option.label)) },
                        modifier = Modifier.testTag("announcement.lifetime.${option.name}")
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Button(
                    onClick = {
                        posting = true
                        // The words leave the box only once they are safe: sent, or queued to send.
                        // A refusal keeps them, so nobody has to type a notice twice.
                        onPost(body.trim(), lifetime.expiry(Instant.now())) { ok ->
                            posting = false
                            if (ok) body = ""
                        }
                    },
                    enabled = !posting && AnnouncementRules.canPost(body, ui),
                    modifier = Modifier.testTag("announcement.post")
                ) { Text(stringResource(if (posting) R.string.announcements_posting else R.string.announcements_post)) }
                // Everyone in the circle is told, and saying so is what makes posting a decision.
                Text(
                    stringResource(R.string.announcements_everyone_told),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val live = AnnouncementRules.live(ui.announcements, current)
        if (live.isEmpty()) {
            // While the first read is still out, the frame's progress bar is the honest answer.
            if (!ui.loading) {
                EmptyState(
                    title = stringResource(R.string.announcements_nothing_announced),
                    description = stringResource(R.string.announcements_short_notices_for_the_circle_dinner_is_a),
                    modifier = Modifier.testTag("announcements.empty")
                )
            }
            return@Column
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
        ) {
            items(live, key = { it.id.value }) { a ->
                AnnouncementLine(
                    announcement = a,
                    mine = a.author == ui.me,
                    readerZone = readerZone,
                    canRemove = AnnouncementRules.canRemove(a, ui.me, ui.canManage),
                    onRemove = { confirming = a }
                )
            }
        }
    }
}

@Composable
private fun AnnouncementLine(announcement: Announcement, mine: Boolean, readerZone: ZoneId, canRemove: Boolean, onRemove: () -> Unit) {
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().testTag("announcement.${announcement.id.value}")
    ) {
        Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(announcement.body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            // Who said it and when: a notice from somebody unknown, with no date, cannot be weighed.
            val author = if (mine) stringResource(R.string.announcements_by_you) else PersonNames.of(announcement.author)
            Text(
                stringResource(R.string.announcements_posted_by, author, PlannerCopy.dateAndTimeOf(announcement.postedAt, readerZone)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                announcement.expiresAt?.let { stringResource(R.string.announcements_until, PlannerCopy.dateAndTimeOf(it, readerZone)) }
                    ?: stringResource(R.string.announcements_until_taken_down),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("announcement.expiry.${announcement.id.value}")
            )
            if (canRemove) {
                TextButton(onClick = onRemove, modifier = Modifier.testTag("announcement.remove.${announcement.id.value}")) {
                    Text(stringResource(R.string.planner_take_down))
                }
            }
        }
    }
}

private const val TICK_MILLIS = 30_000L
