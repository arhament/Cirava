package com.cirava.app.features.navigation

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.domain.navigation.GuidanceState
import com.cirava.app.domain.navigation.RouteId
import com.cirava.app.domain.navigation.TripState
import java.time.Instant

/**
 * The trip, on the map screen: where you are going, how far, how long, when you will
 * arrive, and the one large action that matters at this moment. No floating panel, no
 * second map, and nothing stated that Cirava cannot stand behind — a stale estimate says
 * so instead of showing a time (docs/adr/0043).
 */
@Composable
fun TripSection(
    ui: TripUi,
    onChoose: (RouteId) -> Unit,
    onStart: () -> Unit,
    onStartGuidance: () -> Unit,
    onStopGuidance: () -> Unit,
    onCancel: () -> Unit,
    onClear: () -> Unit,
    onOverview: () -> Unit,
    onToggleAudience: (com.cirava.app.domain.circle.CircleId) -> Unit,
    modifier: Modifier = Modifier,
    now: Instant = Instant.now(),
    /** "Check on me if I don't arrive" (Phase 18). */
    onWatchArrival: () -> Unit = {}
) {
    val snapshot = ui.snapshot
    val trip = snapshot.trip
    if (trip == null) {
        if (!ui.routingAvailable) {
            Text(
                GuidanceCopy.NO_ROUTING.resolve(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.testTag("trip.unavailable")
            )
        } else if (snapshot.planning) {
            Text(stringResource(R.string.trip_planning_a_route), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.testTag("trip.planning"))
        } else {
            snapshot.error?.let {
                Text(GuidanceCopy.routeError(it).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.testTag("trip.error"))
            }
        }
        // Why a trip could not be planned ("Cirava needs your position first") — said even though no trip
        // exists yet. It was shown only beside a trip, so "Share a trip" without a location fix looked
        // like a button that ignored the tap (found on the phone, 2026-11-23).
        ui.message?.let {
            Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = modifier.testTag("trip.message"))
        }
        return
    }

    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(trip.destination.label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("trip.destination"))
            trip.destination.address?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // A member's position is a snapshot, and an old one must be called old.
            if (trip.destination.isSnapshotStale(now)) {
                Text(
                    stringResource(R.string.trip_this_was_their_position_a_while_ago_they),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("trip.stale.destination")
                )
            }

            val remaining = snapshot.progress?.metresRemaining ?: trip.route.distanceMeters
            Text(
                GuidanceCopy.routeSummary(trip.route.mode, remaining, snapshot.eta?.remaining?.seconds ?: trip.route.duration.seconds).resolve(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("trip.distance")
            )
            Text(
                GuidanceCopy.eta(snapshot.eta, now).resolve(),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("trip.eta")
            )
            Text(GuidanceCopy.tripState(trip.state).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("trip.state"))
            GuidanceCopy.arrival(snapshot.arrival.state)?.let {
                Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("trip.arrival"))
            }
            ui.guidance.progress?.delay?.let(GuidanceCopy::delay)?.let {
                Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (trip.state.isLive) {
                snapshot.progress?.let { progress ->
                    LinearProgressIndicator(
                        progress = { progress.fractionTravelled.toFloat() },
                        modifier = Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("trip.progress")
                    )
                }
            }

            // Alternatives are only meaningful before departure, and they cost nothing to switch.
            val alternatives = snapshot.routes?.alternatives.orEmpty()
            if (trip.state == TripState.Planned && alternatives.isNotEmpty()) {
                Text(stringResource(R.string.trip_other_ways), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    snapshot.routes!!.all.forEach { option ->
                        FilterChip(
                            selected = option.id == trip.route.id,
                            onClick = { onChoose(option.id) },
                            label = { Text(GuidanceCopy.routeOption(option.label, option.distanceMeters, option.duration.seconds).resolve()) },
                            modifier = Modifier.testTag("trip.route.${option.id.value}")
                        )
                    }
                }
            }

            // Who may follow this trip. Nothing is selected until the person selects it, and the
            // same control withdraws a circle mid-journey — sharing and stopping are one decision
            // in one place, not a setting buried somewhere else (docs/adr/0043).
            if (!trip.state.isTerminal && ui.audience.isNotEmpty()) {
                Text(
                    if (ui.sharing) stringResource(R.string.trip_following_this_trip) else stringResource(R.string.trip_let_a_circle_follow_this_trip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("trip.share.title")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    ui.audience.forEach { option ->
                        FilterChip(
                            selected = option.selected,
                            onClick = { onToggleAudience(option.circleId) },
                            label = { Text(option.name) },
                            modifier = Modifier.testTag("trip.share.${option.circleId.value}")
                        )
                    }
                }
                Text(
                    if (ui.sharing) stringResource(R.string.trip_they_can_see_where_you_re_heading_and_wh)
                    else stringResource(R.string.trip_nobody_can_see_this_trip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("trip.share.state")
                )
            }

            // A check-in that ends when this trip arrives (Phase 18). Offered only for a shared trip,
            // because only a shared trip's arrival reaches the server that ends the check-in.
            when (val watch = ui.watch) {
                TripWatchState.NotOffered -> Unit
                TripWatchState.NeedsSharing -> Text(
                    stringResource(R.string.trip_share_this_trip_with_a_circle_to_have_th),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("trip.watch.needsshare")
                )
                is TripWatchState.Offer -> OutlinedButton(onClick = onWatchArrival, modifier = Modifier.testTag("trip.watch.start")) {
                    Text(stringResource(R.string.trip_watch_offer, watch.circleName.resolve()))
                }
                is TripWatchState.Watching -> Text(
                    stringResource(
                        R.string.trip_watch_active,
                        watch.circleName.resolve(),
                        com.cirava.app.core.design.component.PhoneClock.shortTime().withZone(java.time.ZoneId.systemDefault()).format(watch.until)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("trip.watch.active")
                )
            }

            ui.message?.let {
                Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("trip.message"))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                when {
                    trip.state == TripState.Planned -> {
                        Button(onClick = onStart, modifier = Modifier.testTag("trip.start")) { Text(stringResource(R.string.trip_start_trip)) }
                        OutlinedButton(onClick = onClear, modifier = Modifier.testTag("trip.discard")) { Text(stringResource(R.string.trip_discard)) }
                    }
                    trip.state.isLive -> {
                        if (ui.guidance.state == GuidanceState.Guiding) {
                            OutlinedButton(onClick = onStopGuidance, modifier = Modifier.testTag("trip.stopnav")) { Text(stringResource(R.string.trip_stop_navigation)) }
                        } else if (ui.guidance.canStart) {
                            Button(onClick = onStartGuidance, modifier = Modifier.testTag("trip.startnav")) { Text(stringResource(R.string.trip_navigate)) }
                        } else {
                            val openDirections = com.cirava.app.core.navigation.rememberOpenDirections()
                            Button(
                                onClick = { openDirections(trip.destination.coordinate, trip.destination.label) },
                                modifier = Modifier.testTag("trip.directions")
                            ) { Text(stringResource(R.string.directions_open)) }
                        }
                        OutlinedButton(onClick = onCancel, modifier = Modifier.testTag("trip.cancel")) { Text(stringResource(R.string.trip_end_trip)) }
                    }
                    else -> OutlinedButton(onClick = onClear, modifier = Modifier.testTag("trip.done")) { Text(stringResource(R.string.trip_done)) }
                }
                TextButton(onClick = onOverview, modifier = Modifier.testTag("trip.overview")) { Text(stringResource(R.string.trip_overview)) }
            }

            // When guidance cannot be offered, say why rather than showing a dead button.
            if (trip.state.isLive && !ui.guidance.canStart && ui.guidance.state != GuidanceState.Guiding) {
                GuidanceCopy.unavailable(ui.guidance)?.let {
                    Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("trip.nav.unavailable"))
                }
            }
        }
    }
}
