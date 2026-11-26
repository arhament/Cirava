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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.planner.AttendeeArrival
import com.cirava.app.domain.planner.GatheringPhase
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.Rsvp
import java.time.Instant
import java.time.ZoneId

/**
 * One gathering: when, where, who is coming, and the two decisions this person can make
 * about it (docs/adr/0044).
 *
 * The two decisions are kept visibly separate, because they are separate: answering the
 * invitation, and choosing whether the circle may see you on your way. A single control
 * would quietly turn "I'll be there" into "follow me there", which is the opposite of what
 * this product is for.
 */
@Composable
fun GatheringDetailScreen(
    view: GatheringView?,
    attendees: List<AttendeeArrival>,
    readerZone: ZoneId,
    now: Instant,
    canEdit: Boolean,
    onRespond: (Rsvp, Boolean) -> Unit,
    /**
     * Hands the venue to the trip flow. Null when there is no way to get there honestly — no
     * backend to plan a route with, or a gathering that has been called off — and the button
     * is then absent rather than present and dead (docs/adr/0044).
     */
    onNavigate: (() -> Unit)?,
    onCancel: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The reader planned it. A host is never "not invited" to their own gathering (found on the phone). */
    isHost: Boolean = false,
    /** The reader, whose own line reads "You" and not their name or a code. */
    me: com.cirava.app.domain.identity.AccountId? = null,
    /** Opens the form on this gathering. Null where editing is not offered. */
    onEdit: (() -> Unit)? = null,
    /** A change is on its way to the server, and why the last one did not get there. */
    saving: Boolean = false,
    problem: String? = null
) {
    if (view == null) {
        EmptyState(
            title = stringResource(R.string.gathering_detail_that_gathering_isn_t_here),
            description = stringResource(R.string.gathering_detail_it_may_have_been_called_off_or_you_may_n),
            actionLabel = stringResource(R.string.gathering_detail_back),
            onAction = onBack,
            modifier = modifier.testTag("gathering.absent")
        )
        return
    }

    val gathering = view.gathering
    // Sharing the journey is a choice of its own, and the switch opens where the person left
    // it — not always off, which would be the app misreporting their own decision back to them.
    var shareArrival by remember(gathering.id, view.sharingArrival) { mutableStateOf(view.sharingArrival) }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(CiravaSpacing.md)
            .testTag("gathering.detail"),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        Text(gathering.title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("gathering.title"))

        Text(
            PlannerCopy.phase(gathering.phaseAt(now)).resolve(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("gathering.phase")
        )

        Text(
            stringResource(R.string.planner_pair, PlannerCopy.dayOf(gathering.window.startsAt.atZone(gathering.window.zone).toLocalDate()), PlannerCopy.whenIs(gathering.window).resolve()),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag("gathering.when")
        )
        PlannerCopy.zoneNote(gathering.window, readerZone)?.resolve()?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("gathering.zone"))
        }

        gathering.notes?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        gathering.venue?.let { venue ->
            Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    Text(venue.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("gathering.venue"))
                    venue.address?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // Hands the venue to the existing trip flow; this screen plans no route itself.
                    if (onNavigate != null) {
                        Button(onClick = onNavigate, modifier = Modifier.testTag("gathering.navigate")) { Text(stringResource(R.string.gathering_detail_navigate)) }
                    }
                }
            }
        }

        HorizontalDivider()

        if (isHost) {
            Text(
                stringResource(R.string.gathering_detail_you_are_hosting),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("gathering.hosting")
            )
        } else if (view.myRsvp == null) {
            // Never asked is not the same as not answered, and the screen says which.
            Text(
                stringResource(R.string.gathering_detail_you_re_not_invited_to_this_one_you_can_s),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("gathering.notinvited")
            )
        } else if (!gathering.isCancelled) {
            Text(stringResource(R.string.gathering_detail_are_you_going), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                for (answer in listOf(Rsvp.Going, Rsvp.Maybe, Rsvp.Declined)) {
                    FilterChip(
                        selected = view.myRsvp == answer,
                        onClick = { onRespond(answer, shareArrival) },
                        label = { Text(PlannerCopy.rsvp(answer).resolve()) },
                        modifier = Modifier.testTag("gathering.rsvp.${answer.name}")
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = CiravaSpacing.xs),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.gathering_detail_let_them_see_you_on_the_way), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(R.string.gathering_detail_only_for_this_gathering_and_only_until_i),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = shareArrival,
                    onCheckedChange = { shareArrival = it; view.myRsvp?.let { answer -> if (answer != Rsvp.Pending) onRespond(answer, it) } },
                    modifier = Modifier.testTag("gathering.share")
                )
            }
        }

        HorizontalDivider()

        Text(PlannerCopy.summary(view.summary).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("gathering.summary"))

        attendees.forEach { line ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("gathering.attendee.${line.accountId.value}"),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Who, then their answer: an RSVP without a name says nothing.
                val who = if (line.accountId == me) stringResource(R.string.circle_detail_you) else com.cirava.app.domain.identity.PersonNames.of(line.accountId)
                Text(stringResource(R.string.planner_pair, who, PlannerCopy.rsvp(line.rsvp).resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    PlannerCopy.arrivalLine(line, readerZone).resolve(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (saving) {
            Text(
                stringResource(R.string.planner_copy_sync_saving),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("gathering.saving").semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }
            )
        }
        problem?.let { com.cirava.app.core.design.component.DegradedBanner(message = it, modifier = Modifier.testTag("gathering.problem")) }

        if (canEdit && !gathering.isCancelled) {
            // [canEdit] is "may call it off": the host, or the circle's owner or admin. Changing it is the host's alone --
            // the server refuses anybody else -- so an owner looking at somebody else's plans is offered no Edit that
            // would only end in "You can't do that here" (found 2026-11-26).
            if (isHost) onEdit?.let { edit ->
                OutlinedButton(onClick = edit, enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("gathering.edit")) {
                    Text(stringResource(R.string.gathering_detail_edit))
                }
            }
            // Calling it off tells everybody it was planned with; one stray tap should not do that.
            var confirming by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
            OutlinedButton(onClick = { confirming = true }, enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("gathering.cancel")) {
                Text(stringResource(R.string.gathering_detail_call_this_off))
            }
            if (confirming) {
                com.cirava.app.core.design.component.ConfirmDialog(
                    title = stringResource(R.string.gathering_cancel_confirm_title),
                    body = stringResource(R.string.gathering_cancel_confirm_body),
                    confirmLabel = stringResource(R.string.gathering_cancel_confirm),
                    onConfirm = onCancel,
                    onDismiss = { confirming = false },
                    tag = "gathering.cancel"
                )
            }
        }
    }
}
