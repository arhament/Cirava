package com.cirava.app.features.driving

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.ErrorState
import com.cirava.app.domain.driving.DrivingConfidence
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.features.location.LocationHost
import com.cirava.app.features.location.PermissionResult
import com.cirava.app.features.safety.SafetyCopy

/**
 * Driving mode: one large control, the elapsed time, and what Cirava can see — nothing
 * that invites interaction while moving (docs/adr/0023). This is a location-visible
 * screen: the existing location host collects while it is shown and stops when it
 * goes, exactly as the map does; starting driving mode is the tap that asks for it.
 */
@Composable
fun DrivingHomeScreen(
    host: DrivingHost,
    location: LocationHost,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSafety: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.overview.collectAsStateWithLifecycle()
    val presentation by location.presentation.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    LifecycleStartEffect(host, location) {
        host.screenStarted()
        location.screenStarted()
        onStopOrDispose {
            host.screenStopped()
            location.screenStopped()
        }
    }
    LifecycleResumeEffect(location) {
        location.resumed()
        onPauseOrDispose { }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        location.onPermissionResult(
            PermissionResult(
                fineGranted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true,
                coarseGranted = result[Manifest.permission.ACCESS_COARSE_LOCATION] == true,
                canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) ?: true
            )
        )
    }
    DrivingHomeContent(
        state = state,
        location = presentation,
        onBack = onBack,
        onStart = {
            location.startCollecting()
            if (presentation.remediation == LocationRemediation.RequestPermission) {
                permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            host.startDriving()
        },
        onEnd = { id ->
            host.endDriving(id)
            location.stopCollecting()
        },
        onOpenSettings = onOpenSettings,
        onOpenSafety = onOpenSafety,
        onReset = host::resetStore,
        modifier = modifier
    )
}

@Composable
fun DrivingHomeContent(
    state: DrivingOverviewState,
    location: LocationPresentationModel,
    onBack: () -> Unit,
    onStart: () -> Unit,
    onEnd: (DrivingSessionId) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSafety: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("Circles") }
                Text("Driving", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenSettings) { Text("Settings") }
            }
            when (state) {
                DrivingOverviewState.NoSession -> CiravaStateContainer { Text("Sign in to use driving mode", style = MaterialTheme.typography.titleMedium) }
                DrivingOverviewState.Loading -> Unit
                is DrivingOverviewState.Unavailable -> ErrorState(
                    title = if (state.status == DrivingStoreStatus.KeyUnavailable) "Driving records can't be unlocked" else "Driving records can't be read",
                    description = "The stored driving records on this phone failed their integrity check. Nothing from them is shown. You can clear them and start again.",
                    retryLabel = "Clear driving records",
                    onRetry = onReset
                )
                is DrivingOverviewState.Content -> Content(state, location, onStart, onEnd, onOpenSafety)
            }
        }
    }
}

@Composable
private fun Content(
    state: DrivingOverviewState.Content,
    location: LocationPresentationModel,
    onStart: () -> Unit,
    onEnd: (DrivingSessionId) -> Unit,
    onOpenSafety: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = CiravaSpacing.lg)
            .padding(bottom = CiravaSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        val active = state.active
        if (active != null) {
            val elapsed = DrivingCopy.duration(active.elapsedAt(state.now))
            Surface(
                tonalElevation = CiravaElevation.raised,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Driving mode on, $elapsed" }
            ) {
                Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    Text("Driving mode on", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                    Text("Since ${DrivingCopy.time(active.startedAt)} · $elapsed", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.shareCircleName?.let { Text("$it can see this", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        ?: Text("Private — nobody else can see this", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // One large control; ending needs no confirmation, because a session can simply be started again.
            Button(onClick = { onEnd(active.id) }, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text("End driving", style = MaterialTheme.typography.titleMedium)
            }
        } else {
            Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text("Start driving", style = MaterialTheme.typography.titleMedium)
            }
            Text(DrivingCopy.NOT_NAVIGATION, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        state.safety?.let { session ->
            Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    Text("Check-in running · ${SafetyCopy.remaining(session, state.now).lowercase()}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    TextButton(onClick = onOpenSafety) { Text("Open safety") }
                }
            }
        }

        HorizontalDivider()
        Text("What Cirava can see right now", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        val a = state.assessment
        Text(DrivingCopy.confidence(a.confidence), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        a.reasons.forEach { Text("· ${DrivingCopy.reason(it)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        DrivingCopy.elevatedFor(a)?.let { Text("· $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text("Location: ${location.headline}${location.ageLabel?.let { " · $it" } ?: ""}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        location.caveats.forEach { Text("· $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (a.confidence == DrivingConfidence.Unknown && location.remediation != null && active != null) {
            DegradedBanner(message = "Cirava can't see movement", detail = location.detail ?: location.headline)
        }
        Text(DrivingCopy.OBSERVATION_LIMIT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (active != null && state.preferences.distractionAwareness) {
            HorizontalDivider()
            Text("Phone use", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(DrivingCopy.interactions(active), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(DrivingCopy.INTERACTION_CAVEAT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (state.recent.isNotEmpty()) {
            HorizontalDivider()
            Text("Recent", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            state.recent.forEach { Text(DrivingCopy.sessionSummary(it, state.now), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text("Kept for 7 days on this phone as a summary — no route, no positions.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(DrivingCopy.REMOTE_LIMITATION, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
