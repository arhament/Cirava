package com.cirava.app.features.notifications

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
    modifier: Modifier = Modifier
) {
    val p = state.preferences
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink("You", onClick = onBack)
            Text("Notifications", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "Cirava notifies you when something matters — someone joins, sharing changes, someone needs you, your session ends — not every time something happens.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when (state.permission) {
                NotificationPermissionStatus.Granted -> Text("Notifications are on for this phone.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                NotificationPermissionStatus.Denied -> {
                    DegradedBanner(
                        message = "Notifications are off for this phone",
                        detail = if (state.permissionPermanentlyDenied) "Android is no longer asking. Turn them on in settings if you want to hear about changes while Cirava is closed."
                        else "You'll still see changes inside the app. Turn notifications on to hear about them while Cirava is closed."
                    )
                    if (state.permissionPermanentlyDenied) Button(onClick = onOpenSettings) { Text("Open notification settings") }
                    else Button(onClick = onRequestPermission) { Text("Turn on notifications") }
                }
            }

            HorizontalDivider()

            SwitchRow("Circle activity", "Who joined, left, or changed role; a circle ending.", p.circleEnabled, onCircle)
            SwitchRow("Location sharing", "Someone starting or stopping sharing with you.", p.locationEnabled, onLocation)
            SwitchRow("Safety activity", "Someone in your circles starting or finishing a check-in.", p.safetyEnabled, onSafety)
            SwitchRow("Driving activity", "Someone who chose to share it with you starting or ending driving mode.", p.drivingEnabled, onDriving)
            SwitchRow("Messages", "New messages in your conversations. A muted conversation stays quiet either way.", p.messagingEnabled, onMessaging)
            Text(
                "Safety alerts — someone asking for help or not confirming they're okay — and security notices can't be switched off here. Android's own channel settings still apply.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            SwitchRow("Quiet hours", "Routine updates wait until quiet hours end; you'll see them in the app first.", p.quiet.enabled, onQuietEnabled)
            if (p.quiet.enabled) {
                TimeStepper("From", p.quiet.start) { onQuietWindow(it, p.quiet.end) }
                TimeStepper("Until", p.quiet.end) { onQuietWindow(p.quiet.start, it) }
                Text("Every day, in this phone's time zone.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

@Composable
private fun TimeStepper(label: String, time: LocalTime, onChange: (LocalTime) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
        Text("$label ${time.toString().take(5)}", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { onChange(time.minusHours(1)) }) { Text("−1h") }
        OutlinedButton(onClick = { onChange(time.plusHours(1)) }) { Text("+1h") }
    }
}

@Preview(name = "Notifications · light", showBackground = true)
@Composable
private fun SettingsPreview() {
    CiravaTheme {
        NotificationSettingsContent(
            state = NotificationSettingsState(NotificationPreferences.Default, NotificationPermissionStatus.Denied, false),
            onBack = {}, onCircle = {}, onLocation = {}, onSafety = {}, onDriving = {}, onMessaging = {}, onQuietEnabled = {}, onQuietWindow = { _, _ -> },
            onRequestPermission = {}, onOpenSettings = {}
        )
    }
}
