package com.cirava.app.features.location

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.data.location.cloud.RealtimeState
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.PauseReason
import com.cirava.app.domain.location.cloud.PublishingMode
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.contract.v1.RealtimeModes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.time.Duration.Companion.seconds

/**
 * The privacy surface of the location cloud (docs/adr/0038 §15–16, §89–92, §148): what is
 * being sent, to whom, until when, and how to stop — all from the server's answer, never
 * from a local guess. No audience categories are invented: sharing is per person, per circle.
 */
@Composable
fun CloudSharingSection(host: CloudSharingHost, now: Instant, modifier: Modifier = Modifier) {
    val ui by host.ui.collectAsStateWithLifecycle()
    CloudSharingContent(ui, now, host, modifier)
}

@Composable
fun CloudSharingContent(ui: CloudSharingUi, now: Instant, host: CloudSharingHost, modifier: Modifier = Modifier) {
    val time = remember { DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
        HorizontalDivider()
        Text(stringResource(R.string.cloud_sharing_sharing_with_cirava), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        if (!ui.available) {
            Text(stringResource(R.string.cloud_sharing_this_build_has_no_cirava_service_configu), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        Text(publicationLine(ui.publication, now, time), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("location.cloud.status"))
        ui.problem?.let { DegradedBanner(message = it) }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.cloud_sharing_share_my_location), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(if (ui.given.isEmpty()) stringResource(R.string.cloud_sharing_nobody_can_see_you_until_you_choose_some) else stringResource(R.string.cloud_sharing_only_the_people_listed_below), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = ui.enabled, onCheckedChange = host::setEnabled, modifier = Modifier.testTag("location.cloud.enabled").semantics { contentDescription = "Share my location" })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.cloud_sharing_keep_sharing_when_the_app_is_closed), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.cloud_sharing_shows_a_notification_the_whole_time_with), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = ui.continuous, onCheckedChange = host::setContinuous, modifier = Modifier.testTag("location.cloud.continuous").semantics { contentDescription = "Keep sharing when the app is closed" })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.cloud_sharing_share_approximately_about_a_neighbourhoo), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Switch(checked = ui.precision == LocationPrecision.Approximate, onCheckedChange = { host.setPrecision(if (it) LocationPrecision.Approximate else LocationPrecision.Precise) }, modifier = Modifier.semantics { contentDescription = "Share approximately" })
        }

        Text(stringResource(R.string.cloud_sharing_who_can_see_me), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        if (ui.given.isEmpty()) {
            Text(stringResource(R.string.cloud_sharing_no_one_being_in_a_circle_never_shares_yo), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("location.cloud.nobody"))
        } else ui.given.forEach { g ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(com.cirava.app.domain.identity.PersonNames.of(g.grant.recipient) + (g.circleName?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(g.grant.expiresAt?.let { "Until " + time.format(it) + " · " + remaining(it, now) } ?: stringResource(R.string.cloud_sharing_until_you_stop), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { host.revoke(g.grant.id.value) }, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.revoke." + g.grant.id.value)) { Text(stringResource(R.string.cloud_sharing_stop)) }
            }
        }
        if (ui.given.isNotEmpty()) OutlinedButton(onClick = host::stopSharing, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.stopAll")) { Text(stringResource(R.string.cloud_sharing_stop_sharing_with_everyone)) }

        if (ui.shareable.isNotEmpty()) {
            Text(stringResource(R.string.cloud_sharing_share_with), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            ui.shareable.forEach { s ->
                var picking by remember(s) { mutableStateOf(false) }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(com.cirava.app.domain.identity.PersonNames.of(s.account) + " · " + s.circleName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                        TextButton(onClick = { picking = !picking }, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.share." + s.account.value)) { Text(if (picking) stringResource(R.string.cloud_sharing_cancel) else stringResource(R.string.cloud_sharing_share)) }
                    }
                    if (picking) Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                        ShareDuration.entries.forEach { d ->
                            OutlinedButton(onClick = { picking = false; host.share(s, d.seconds) }, modifier = Modifier.testTag("location.cloud.share." + s.account.value + "." + d.name)) { Text(d.label) }
                        }
                    }
                }
            }
        }

        if (ui.receivedFrom.isNotEmpty()) {
            Text(stringResource(R.string.cloud_sharing_with_you, ui.receivedFrom.joinToString { com.cirava.app.domain.identity.PersonNames.of(it) }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(realtimeLine(ui.realtime, ui.realtimeMode), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("location.cloud.realtime"))
    }
}

/** One honest line about what this phone is sending (docs/adr/0038 §16, §148). */
internal fun publicationLine(p: LocationPublicationState, now: Instant, time: DateTimeFormatter): String = when (p) {
    LocationPublicationState.NotSharing -> "Not sharing. Your location is private."
    LocationPublicationState.Preparing -> "Sharing is on. Waiting for a fix worth sending…"
    is LocationPublicationState.Sharing -> "Sharing" + (if (p.mode == PublishingMode.Continuous) " (also when the app is closed)" else " while the app is open") +
        (p.lastPublishedAt?.let { ". Last sent " + LocationCopy.age(java.time.Duration.between(it, now).let { d -> d.seconds.coerceAtLeast(0).seconds }) } ?: "") + "."
    is LocationPublicationState.Paused -> when (p.reason) {
        PauseReason.Offline -> "Can't reach Cirava right now. Your last position was sent" + (p.lastPublishedAt?.let { " at " + time.format(it) } ?: " never") + "."
        PauseReason.NoFix -> "Sharing is on. No usable position yet."
        PauseReason.PowerSave -> "Battery saver is limiting updates."
        PauseReason.PermissionRestricted -> "Location access is off, so nothing can be sent."
        PauseReason.ServicesDisabled -> "Location is turned off on this phone, so nothing can be sent."
        PauseReason.RateLimited -> "Cirava asked this phone to slow down. Updates resume shortly."
    }
    is LocationPublicationState.Unavailable -> when (p.reason) {
        RemoteLocationUnavailableReason.SessionEnded -> "Your session ended. Sign in again to share."
        RemoteLocationUnavailableReason.ServerUnavailable -> "Cirava is temporarily unavailable. Nothing is being sent."
        else -> "Cirava refused this phone's updates."
    }
    LocationPublicationState.Revoked -> "Nobody can see you: you haven't shared with anyone, or every share has ended."
}

internal fun realtimeLine(state: RealtimeState, mode: String): String = when {
    mode == RealtimeModes.POLL -> "Others' locations: checked every 10 seconds while the app is open."
    state is RealtimeState.Connected -> "Others' locations: live updates connected."
    state is RealtimeState.Connecting -> "Others' locations: connecting…"
    state is RealtimeState.Closed -> "Others' locations: live updates ended (" + state.reason + ")."
    else -> "Others' locations: not connected; the last known positions are shown as such."
}

private fun remaining(until: Instant, now: Instant): String {
    val s = java.time.Duration.between(now, until).seconds
    return if (s <= 0) "ending" else if (s < 60) "${s}s left" else if (s < 3600) "${s / 60} min left" else "${s / 3600}h ${(s % 3600) / 60}m left"
}
