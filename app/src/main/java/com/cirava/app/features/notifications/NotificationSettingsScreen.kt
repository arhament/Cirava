package com.cirava.app.features.notifications

import androidx.compose.runtime.setValue
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.notification.NotificationPermissionStatus
import com.cirava.app.domain.notification.NotificationPreferences
import com.cirava.app.ui.theme.CiravaTheme
import java.time.LocalTime

/**
 * Three real controls and the permission state — nothing speculative. The platform
 * dialog is launched only from the button here (or from the in-app banner), never at
 * launch; a permanent denial routes to settings instead of a dialog Android will not
 * show.
 */
@Composable
fun NotificationSettingsScreen(
    host: NotificationsHost,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    LifecycleResumeEffect(host) {
        host.resumed()
        onPauseOrDispose { }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val canAskAgain = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) ?: true
        } else true
        host.onPermissionResult(granted, canAskAgain)
    }
    NotificationSettingsContent(
        state = state,
        onBack = onBack,
        onCircle = host::setCircleEnabled,
        onLocation = host::setLocationEnabled,
        onSafety = host::setSafetyEnabled,
        onDriving = host::setDrivingEnabled,
        onMessaging = host::setMessagingEnabled,
        onPlanner = host::setPlannerEnabled,
        onQuietEnabled = host::setQuietEnabled,
        onQuietWindow = host::setQuietWindow,
        onRequestPermission = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else host.resumed()
        },
        onOpenSettings = {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure {
                runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
            }
        },
        modifier = modifier
    )
}

@Composable
fun NotificationSettingsContent(
    state: NotificationSettingsState,
    onBack: () -> Unit,
    onCircle: (Boolean) -> Unit,
    onLocation: (Boolean) -> Unit,
    onSafety: (Boolean) -> Unit,
    onDriving: (Boolean) -> Unit,
    onMessaging: (Boolean) -> Unit,
    onQuietEnabled: (Boolean) -> Unit,
    onQuietWindow: (LocalTime, LocalTime) -> Unit,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Gatherings, reminders and announcements. Optional only so older call sites keep compiling. */
    onPlanner: (Boolean) -> Unit = {},
    /** Whether quiet hours read 24-hour. Null follows the phone's own clock setting. */
    is24Hour: Boolean? = null
) {
    val p = state.preferences
    val twentyFour = is24Hour ?: com.cirava.app.core.design.component.rememberIs24HourClock()
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.notification_settings_you), onClick = onBack)
            Text(stringResource(R.string.notification_settings_notifications), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.notification_settings_cirava_notifies_you_when_something_matte),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when (state.permission) {
                NotificationPermissionStatus.Granted -> Text(stringResource(R.string.notification_settings_notifications_are_on_for_this_phone), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                NotificationPermissionStatus.Denied -> {
                    DegradedBanner(
                        message = stringResource(R.string.notification_settings_notifications_are_off_for_this_phone),
                        detail = if (state.permissionPermanentlyDenied) stringResource(R.string.notification_settings_android_is_no_longer_asking_turn_them_on)
                        else stringResource(R.string.notification_settings_you_ll_still_see_changes_inside_the_app)
                    )
                    if (state.permissionPermanentlyDenied) Button(onClick = onOpenSettings) { Text(stringResource(R.string.notification_settings_open_notification_settings)) }
                    else Button(onClick = onRequestPermission) { Text(stringResource(R.string.notification_settings_turn_on_notifications)) }
                }
            }

            HorizontalDivider()

            SwitchRow(stringResource(R.string.notification_settings_circle_activity), stringResource(R.string.notification_settings_who_joined_left_or_changed_role_a_circle), p.circleEnabled, onCircle)
            SwitchRow(stringResource(R.string.notification_settings_location_sharing), stringResource(R.string.notification_settings_someone_starting_or_stopping_sharing_wit), p.locationEnabled, onLocation)
            SwitchRow(stringResource(R.string.notification_settings_safety_activity), stringResource(R.string.notification_settings_someone_in_your_circles_starting_or_fini), p.safetyEnabled, onSafety)
            SwitchRow(stringResource(R.string.notification_settings_driving_activity), stringResource(R.string.notification_settings_someone_who_chose_to_share_it_with_you_s), p.drivingEnabled, onDriving)
            SwitchRow(stringResource(R.string.notification_settings_messages), stringResource(R.string.notification_settings_new_messages_in_your_conversations_a_mut), p.messagingEnabled, onMessaging)
            // The planner had a preference and no switch: once gatherings and notices started reaching
            // people, there was no way to turn them off short of the system's per-app switch.
            SwitchRow(stringResource(R.string.notification_settings_plans), stringResource(R.string.notification_settings_plans_detail), p.plannerEnabled, onPlanner)
            Text(
                stringResource(R.string.notification_settings_safety_alerts_someone_asking_for_help_or),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            SwitchRow(stringResource(R.string.notification_settings_quiet_hours), stringResource(R.string.notification_settings_routine_updates_wait_until_quiet_hours_e), p.quiet.enabled, onQuietEnabled)
            if (p.quiet.enabled) {
                TimeField(stringResource(R.string.notification_settings_from), p.quiet.start, twentyFour, "quiet.start") { onQuietWindow(it, p.quiet.end) }
                TimeField(stringResource(R.string.notification_settings_until), p.quiet.end, twentyFour, "quiet.end") { onQuietWindow(p.quiet.start, it) }
                Text(stringResource(R.string.notification_settings_every_day_in_this_phone_s_time_zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row is the toggle, and one merged node for accessibility: "Circle activity, on".
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .semantics(mergeDescendants = true) { contentDescription = "$title, ${if (checked) "on" else "off"}" },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * One end of quiet hours: the time as the phone's clock writes it, and a real picker behind it. It was
 * "22:00" with −1h / +1h buttons — 24-hour only, an hour at a time, and no AM/PM on a 12-hour phone.
 */
@Composable
private fun TimeField(label: String, time: LocalTime, is24Hour: Boolean, tag: String, onChange: (LocalTime) -> Unit) {
    var picking by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val shown = com.cirava.app.core.design.component.ClockFormat.format(time, is24Hour, androidx.compose.ui.platform.LocalConfiguration.current.locales[0])
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { picking = true }, modifier = Modifier.semantics { contentDescription = "$label $shown" }.testTag(tag)) { Text(shown) }
    }
    if (picking) {
        com.cirava.app.core.design.component.CiravaTimePickerDialog(
            title = label,
            initial = time,
            is24Hour = is24Hour,
            onConfirm = { onChange(it); picking = false },
            onDismiss = { picking = false },
            tag = tag
        )
    }
}

@Preview(name = "Notifications · light", showBackground = true)
@Composable
private fun SettingsPreview() {
    CiravaTheme {
        NotificationSettingsContent(
            state = NotificationSettingsState(NotificationPreferences.Default, NotificationPermissionStatus.Denied, false),
            onBack = {}, onCircle = {}, onLocation = {}, onSafety = {}, onDriving = {}, onMessaging = {}, onPlanner = {}, onQuietEnabled = {}, onQuietWindow = { _, _ -> },
            onRequestPermission = {}, onOpenSettings = {}
        )
    }
}
