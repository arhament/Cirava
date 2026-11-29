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
import androidx.compose.foundation.layout.padding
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
/**
 * What the sharing section may ask of Android (docs/adr/0054), in Android's supported order: foreground location
 * first, then, separately and explained, "Allow all the time" — which on Android 11+ is chosen on the system's
 * settings page. Pure rendering takes a fixed value, so tests and previews need no platform.
 */
data class SharingPermissionActions(
    val foregroundGranted: Boolean,
    /** Android's own name for the background option ("Allow all the time"), in the phone's language. */
    val backgroundLabel: String?,
    val requestForeground: () -> Unit,
    val requestBackground: () -> Unit,
    /**
     * The phone leaves Cirava out of its battery saving (2026-11-29). Without it some phones (XOS seen on the Infinix)
     * freeze the app in the background, foreground service or not, and positions silently stop.
     */
    val batteryExempt: Boolean = true,
    val openBatterySettings: () -> Unit = {}
) {
    companion object { val None = SharingPermissionActions(true, null, {}, {}) }
}

@Composable
fun CloudSharingSection(host: CloudSharingHost, now: Instant, modifier: Modifier = Modifier) {
    val ui by host.ui.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    fun foregroundNow() = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
        androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    var foreground by remember { mutableStateOf(foregroundNow()) }
    fun batteryExemptNow() = (context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    var batteryExempt by remember { mutableStateOf(batteryExemptNow()) }
    val foregroundLauncher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
        foreground = foregroundNow(); host.permissionsChanged()
    }
    val backgroundLauncher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        foreground = foregroundNow(); host.permissionsChanged()
    }
    // Returning from Android's settings page, or from a revocation there: read again what is allowed.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        foreground = foregroundNow(); batteryExempt = batteryExemptNow(); host.permissionsChanged()
        onPauseOrDispose { }
    }
    val label = remember {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) runCatching { context.packageManager.backgroundPermissionOptionLabel.toString() }.getOrNull() else null
    }
    val actions = SharingPermissionActions(
        foregroundGranted = foreground,
        backgroundLabel = label,
        requestForeground = { foregroundLauncher.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)) },
        // Android 10+: its own request; on 11+ it opens the settings page for Cirava's location, where the person chooses.
        requestBackground = {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) backgroundLauncher.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            else host.permissionsChanged()
        },
        batteryExempt = batteryExempt,
        // Android's own list of battery optimisation; the person chooses Cirava there. No special permission is asked.
        openBatterySettings = {
            val list = android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val details = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", context.packageName, null)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(list) }.recoverCatching { context.startActivity(details) }
        }
    )
    CloudSharingContent(ui, now, host, modifier, actions)
}

@Composable
fun CloudSharingContent(ui: CloudSharingUi, now: Instant, host: CloudSharingHost, modifier: Modifier = Modifier, permissions: SharingPermissionActions = SharingPermissionActions.None) {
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
        // One disclosure, before any system prompt (Play's prominent disclosure; docs/adr/0054).
        var disclosing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        if (disclosing) {
            com.cirava.app.core.design.component.ConfirmDialog(
                title = stringResource(R.string.cloud_sharing_disclosure_title),
                body = stringResource(R.string.cloud_sharing_disclosure_body),
                confirmLabel = stringResource(R.string.cloud_sharing_disclosure_confirm),
                onConfirm = { disclosing = false; host.turnOnContinuous(); if (!permissions.foregroundGranted) permissions.requestForeground() },
                onDismiss = { disclosing = false },
                tag = "location.cloud.disclosure"
            )
        }
        if (ui.decision == com.cirava.app.data.location.cloud.SharingDecision.NotConfigured) {
            androidx.compose.material3.Card(modifier = Modifier.fillMaxWidth().testTag("location.cloud.choice")) {
                Column(modifier = Modifier.fillMaxWidth().padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    Text(stringResource(R.string.cloud_sharing_choice_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.cloud_sharing_choice_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                        androidx.compose.material3.Button(onClick = { disclosing = true }, modifier = Modifier.testTag("location.cloud.choice.on")) { Text(stringResource(R.string.cloud_sharing_choice_turn_on)) }
                        TextButton(onClick = host::decline, modifier = Modifier.testTag("location.cloud.choice.notNow")) { Text(stringResource(R.string.cloud_sharing_choice_not_now)) }
                    }
                }
            }
        }
        // Foreground location missing: the Your location screen above already asks for it (one prompt, not two;
        // two phones, 2026-11-28), and the status line says nothing can be sent. Only the background step is asked here.
        if (ui.enabled && ui.continuous && permissions.foregroundGranted && !ui.backgroundAllowed) {
            com.cirava.app.core.design.component.PermissionPrompt(
                title = stringResource(R.string.cloud_sharing_background_title),
                benefit = stringResource(R.string.cloud_sharing_background_body, permissions.backgroundLabel ?: stringResource(R.string.cloud_sharing_background_fallback_label)),
                grantLabel = stringResource(R.string.cloud_sharing_background_button),
                onGrant = permissions.requestBackground,
                modifier = Modifier.testTag("location.cloud.background")
            )
        }
        // Background allowed, but the phone may still freeze Cirava to save battery: said once, with the way out.
        if (ui.enabled && ui.continuous && ui.backgroundAllowed && !permissions.batteryExempt) {
            com.cirava.app.core.design.component.PermissionPrompt(
                title = stringResource(R.string.cloud_sharing_battery_title),
                benefit = stringResource(R.string.cloud_sharing_battery_body),
                grantLabel = stringResource(R.string.cloud_sharing_battery_button),
                onGrant = permissions.openBatterySettings,
                modifier = Modifier.testTag("location.cloud.battery")
            )
        }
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
            // read 2026-11-24 and 2026-11-28): what is collected, that it continues when the app is closed, and what for.
            Switch(
                checked = ui.continuous,
                onCheckedChange = { on -> if (on) disclosing = true else host.setContinuous(false) },
                modifier = Modifier.testTag("location.cloud.continuous").semantics { contentDescription = continuousDescription }
            )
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
            // Everyone in a circle at once: one grant per person, so each can still be stopped on their own.
            ui.shareable.groupBy { it.circleName }.filter { it.value.size > 1 }.forEach { (circleName, people) ->
                var pickingAll by remember(circleName) { mutableStateOf(false) }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cloud_sharing_everyone_in_circle, circleName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                        TextButton(onClick = { pickingAll = !pickingAll }, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.shareAll." + circleName)) { Text(if (pickingAll) stringResource(R.string.cloud_sharing_cancel) else stringResource(R.string.cloud_sharing_share)) }
                    }
                    if (pickingAll) androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                        ShareDuration.entries.forEach { d ->
                            OutlinedButton(onClick = { pickingAll = false; host.shareWith(people, d.seconds) }) { Text(stringResource(d.label)) }
                        }
                    }
                }
            }
            ui.shareable.forEach { s ->
                var picking by remember(s) { mutableStateOf(false) }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cloud_sharing_person_in_circle, com.cirava.app.domain.identity.PersonNames.of(s.account), s.circleName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                        TextButton(onClick = { picking = !picking }, enabled = !ui.busy, modifier = Modifier.testTag("location.cloud.share." + s.account.value)) { Text(if (picking) stringResource(R.string.cloud_sharing_cancel) else stringResource(R.string.cloud_sharing_share)) }
                    }
                    if (picking) androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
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
    LocationPublicationState.NotChosen -> res(R.string.cloud_sharing_line_not_chosen)
    LocationPublicationState.PausedByYou -> res(R.string.cloud_sharing_line_paused_by_you)
    LocationPublicationState.Preparing -> res(R.string.cloud_sharing_line_preparing)
    is LocationPublicationState.Sharing -> {
        val continuous = p.mode == PublishingMode.Continuous
        p.lastPublishedAt?.let { last ->
            val elapsed = java.time.Duration.between(last, now).seconds.coerceAtLeast(0)
            val age = LocationCopy.age(elapsed.seconds)
            // "Live" only while the server accepted a point recently (docs/adr/0054); older is said with its age.
            val live = elapsed <= LIVE_WITHIN_SECONDS
            res(when {
                live && continuous -> R.string.cloud_sharing_line_live_continuous
                live -> R.string.cloud_sharing_line_live_open
                continuous -> R.string.cloud_sharing_line_sharing_continuous_last_sent
                else -> R.string.cloud_sharing_line_sharing_open_last_sent
            }, age)
        } ?: res(if (continuous) R.string.cloud_sharing_line_sharing_continuous else R.string.cloud_sharing_line_sharing_open)
    }
    is LocationPublicationState.Paused -> when (p.reason) {
        PauseReason.Offline -> p.lastPublishedAt?.let { res(R.string.cloud_sharing_line_offline_last_sent_at, time.format(it)) } ?: res(R.string.cloud_sharing_line_offline_never_sent)
        PauseReason.NoFix -> res(R.string.cloud_sharing_line_no_fix)
        PauseReason.PowerSave -> res(R.string.cloud_sharing_line_power_save)
        PauseReason.PermissionRestricted -> res(R.string.cloud_sharing_line_permission_restricted)
        PauseReason.ServicesDisabled -> res(R.string.cloud_sharing_line_services_disabled)
        PauseReason.RateLimited -> res(R.string.cloud_sharing_line_rate_limited)
        PauseReason.BackgroundPermissionRequired -> res(R.string.cloud_sharing_line_background_required)
    }
    is LocationPublicationState.Unavailable -> when (p.reason) {
        RemoteLocationUnavailableReason.SessionEnded -> res(R.string.cloud_sharing_line_session_ended)
        RemoteLocationUnavailableReason.ServerUnavailable -> res(R.string.cloud_sharing_line_server_unavailable)
        else -> res(R.string.cloud_sharing_line_refused)
    }
    LocationPublicationState.Revoked -> res(R.string.cloud_sharing_line_revoked)
}

/**
 * A point the server accepted within this many seconds is "live": the same window as every freshness badge
 * (FreshnessPolicy.liveWithin, 30 s). It was 120 s, and the same position read "Recent, 1 min ago" on its badge and
 * "Sharing live" on this line (two phones, 2026-11-29). A stationary phone sends every 5–10 minutes, so this line
 * usually says "Sharing … Last sent N min ago", which is the truth.
 */
internal val LIVE_WITHIN_SECONDS = com.cirava.app.domain.location.FreshnessPolicy.InitialDefaults.liveWithin.inWholeSeconds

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
