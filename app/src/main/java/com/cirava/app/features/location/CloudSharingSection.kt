package com.cirava.app.features.location

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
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
    val time = remember { com.cirava.app.core.design.component.PhoneClock.shortTime().withZone(ZoneId.systemDefault()) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
        HorizontalDivider()
        Text(stringResource(R.string.cloud_sharing_sharing_with_cirava), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        if (!ui.available) {
            Text(stringResource(R.string.cloud_sharing_this_build_has_no_cirava_service_configu), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        Text(publicationLine(ui.publication, now, time).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("location.cloud.status"))
        ui.problem?.let { DegradedBanner(message = it.resolve()) }
        val shareDescription = stringResource(R.string.cloud_sharing_share_my_location)
        val continuousDescription = stringResource(R.string.cloud_sharing_keep_sharing_when_the_app_is_closed)
        val approximateDescription = stringResource(R.string.cloud_sharing_share_approximately)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.cloud_sharing_share_my_location), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(if (ui.given.isEmpty()) stringResource(R.string.cloud_sharing_nobody_can_see_you_until_you_choose_some) else stringResource(R.string.cloud_sharing_only_the_people_listed_below), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = ui.enabled, onCheckedChange = host::setEnabled, modifier = Modifier.testTag("location.cloud.enabled").semantics { contentDescription = shareDescription })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.cloud_sharing_keep_sharing_when_the_app_is_closed), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.cloud_sharing_shows_a_notification_the_whole_time_with), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // Said before it is turned on, in Google's required terms (Play's background-location disclosure,
            // read 2026-11-24): what is collected, that it continues when the app is closed, and what for.
            var disclosing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            Switch(
                checked = ui.continuous,
                onCheckedChange = { on -> if (on) disclosing = true else host.setContinuous(false) },
                modifier = Modifier.testTag("location.cloud.continuous").semantics { contentDescription = continuousDescription }
            )
            if (disclosing) {
                com.cirava.app.core.design.component.ConfirmDialog(
                    title = stringResource(R.string.cloud_sharing_disclosure_title),
                    body = stringResource(R.string.cloud_sharing_disclosure_body),
                    confirmLabel = stringResource(R.string.cloud_sharing_disclosure_confirm),
                    onConfirm = { host.setContinuous(true) },
                    onDismiss = { disclosing = false },
                    tag = "location.cloud.disclosure"
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.cloud_sharing_share_approximately_about_a_neighbourhoo), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Switch(checked = ui.precision == LocationPrecision.Approximate, onCheckedChange = { host.setPrecision(if (it) LocationPrecision.Approximate else LocationPrecision.Precise) }, modifier = Modifier.semantics { contentDescription = approximateDescription })
        }

        Text(stringResource(R.string.cloud_sharing_who_can_see_me), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        if (ui.given.isEmpty()) {
            Text(stringResource(R.string.cloud_sharing_no_one_being_in_a_circle_never_shares_yo), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("location.cloud.nobody"))
        } else ui.given.forEach { g ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(g.circleName?.let { stringResource(R.string.cloud_sharing_person_in_circle, com.cirava.app.domain.identity.PersonNames.of(g.grant.recipient), it) }
                        ?: com.cirava.app.domain.identity.PersonNames.of(g.grant.recipient), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(g.grant.expiresAt?.let { stringResource(R.string.cloud_sharing_until_time_remaining, time.format(it), remaining(it, now).resolve()) } ?: stringResource(R.string.cloud_sharing_until_you_stop), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                        Text(stringResource(R.string.cloud_sharing_person_in_circle, com.cirava.app.domain.identity.PersonNames.of(s.account), s.circleName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                        TextButton(onClick = { picking = !picking }, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.share." + s.account.value)) { Text(if (picking) stringResource(R.string.cloud_sharing_cancel) else stringResource(R.string.cloud_sharing_share)) }
                    }
                    if (picking) Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                        ShareDuration.entries.forEach { d ->
                            OutlinedButton(onClick = { picking = false; host.share(s, d.seconds) }, modifier = Modifier.testTag("location.cloud.share." + s.account.value + "." + d.name)) { Text(stringResource(d.label)) }
                        }
                    }
                }
            }
        }

        if (ui.receivedFrom.isNotEmpty()) {
            Text(stringResource(R.string.cloud_sharing_with_you, ui.receivedFrom.joinToString { com.cirava.app.domain.identity.PersonNames.of(it) }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(realtimeLine(ui.realtime, ui.realtimeMode).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("location.cloud.realtime"))
    }
}

/** One honest line about what this phone is sending (docs/adr/0038 §16, §148). */
internal fun publicationLine(p: LocationPublicationState, now: Instant, time: DateTimeFormatter): UiText = when (p) {
    LocationPublicationState.NotSharing -> res(R.string.cloud_sharing_line_not_sharing)
    LocationPublicationState.Preparing -> res(R.string.cloud_sharing_line_preparing)
    is LocationPublicationState.Sharing -> {
        val continuous = p.mode == PublishingMode.Continuous
        p.lastPublishedAt?.let { last ->
            val age = LocationCopy.age(java.time.Duration.between(last, now).let { d -> d.seconds.coerceAtLeast(0).seconds })
            res(if (continuous) R.string.cloud_sharing_line_sharing_continuous_last_sent else R.string.cloud_sharing_line_sharing_open_last_sent, age)
        } ?: res(if (continuous) R.string.cloud_sharing_line_sharing_continuous else R.string.cloud_sharing_line_sharing_open)
    }
    is LocationPublicationState.Paused -> when (p.reason) {
        PauseReason.Offline -> p.lastPublishedAt?.let { res(R.string.cloud_sharing_line_offline_last_sent_at, time.format(it)) } ?: res(R.string.cloud_sharing_line_offline_never_sent)
        PauseReason.NoFix -> res(R.string.cloud_sharing_line_no_fix)
        PauseReason.PowerSave -> res(R.string.cloud_sharing_line_power_save)
        PauseReason.PermissionRestricted -> res(R.string.cloud_sharing_line_permission_restricted)
        PauseReason.ServicesDisabled -> res(R.string.cloud_sharing_line_services_disabled)
        PauseReason.RateLimited -> res(R.string.cloud_sharing_line_rate_limited)
    }
    is LocationPublicationState.Unavailable -> when (p.reason) {
        RemoteLocationUnavailableReason.SessionEnded -> res(R.string.cloud_sharing_line_session_ended)
        RemoteLocationUnavailableReason.ServerUnavailable -> res(R.string.cloud_sharing_line_server_unavailable)
        else -> res(R.string.cloud_sharing_line_refused)
    }
    LocationPublicationState.Revoked -> res(R.string.cloud_sharing_line_revoked)
}

internal fun realtimeLine(state: RealtimeState, mode: String): UiText = when {
    mode == RealtimeModes.POLL -> res(R.string.cloud_sharing_realtime_poll)
    state is RealtimeState.Connected -> res(R.string.cloud_sharing_realtime_connected)
    state is RealtimeState.Connecting -> res(R.string.cloud_sharing_realtime_connecting)
    state is RealtimeState.Closed -> res(R.string.cloud_sharing_realtime_closed, state.reason)
    else -> res(R.string.cloud_sharing_realtime_not_connected)
}

private fun remaining(until: Instant, now: Instant): UiText {
    val s = java.time.Duration.between(now, until).seconds
    return when {
        s <= 0 -> res(R.string.cloud_sharing_remaining_ending)
        s < 60 -> res(R.string.cloud_sharing_remaining_seconds, s)
        s < 3600 -> res(R.string.cloud_sharing_remaining_minutes, s / 60)
        else -> res(R.string.cloud_sharing_remaining_hours_minutes, s / 3600, (s % 3600) / 60)
    }
}
