package com.cirava.app.features.driving

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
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
    onBack: (() -> Unit)?,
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
    onBack: (() -> Unit)?,
    onStart: () -> Unit,
    onEnd: (DrivingSessionId) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSafety: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            com.cirava.app.core.design.component.ScreenHeader(title = stringResource(R.string.driving_home_driving), onBack = onBack) {
                TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.driving_home_settings)) }
            }
            when (state) {
                DrivingOverviewState.NoSession -> CiravaStateContainer { Text(stringResource(R.string.driving_home_sign_in_to_use_driving_mode), style = MaterialTheme.typography.titleMedium) }
                DrivingOverviewState.Loading -> Unit
                is DrivingOverviewState.Unavailable -> ErrorState(
                    title = if (state.status == DrivingStoreStatus.KeyUnavailable) stringResource(R.string.driving_home_driving_records_can_t_be_unlocked) else stringResource(R.string.driving_home_driving_records_can_t_be_read),
                    description = stringResource(R.string.driving_home_the_stored_driving_records_on_this_phone),
                    retryLabel = stringResource(R.string.driving_home_clear_driving_records),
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
            val elapsed = DrivingCopy.duration(active.elapsedAt(state.now)).resolve()
            val activeDescription = stringResource(R.string.driving_home_on_description, elapsed)
            Surface(
                tonalElevation = CiravaElevation.raised,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = activeDescription }
            ) {
                Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    Text(stringResource(R.string.driving_home_driving_mode_on), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.driving_home_since_elapsed, DrivingCopy.time(active.startedAt), elapsed), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.shareCircleName?.let { Text(stringResource(R.string.driving_home_circle_can_see, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        ?: Text(stringResource(R.string.driving_home_private_nobody_else_can_see_this), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            // One large control; ending needs no confirmation, because a session can simply be started again.
            Button(onClick = { onEnd(active.id) }, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text(stringResource(R.string.driving_home_end_driving), style = MaterialTheme.typography.titleMedium)
            }
        } else {
            Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                Text(stringResource(R.string.driving_home_start_driving), style = MaterialTheme.typography.titleMedium)
            }
            Text(DrivingCopy.NOT_NAVIGATION.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        state.safety?.let { session ->
            Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    Text(stringResource(R.string.driving_home_check_in_running, SafetyCopy.remainingInline(session, state.now).resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    TextButton(onClick = onOpenSafety) { Text(stringResource(R.string.driving_home_open_safety)) }
                }
            }
        }

        HorizontalDivider()
        Text(stringResource(R.string.driving_home_what_cirava_can_see_right_now), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        val a = state.assessment
        Text(DrivingCopy.confidence(a.confidence).resolve(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        a.reasons.forEach { Text(stringResource(R.string.driving_home_bullet, DrivingCopy.reason(it).resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        DrivingCopy.elevatedFor(a)?.let { Text(stringResource(R.string.driving_home_bullet, it.resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text(location.ageLabel?.let { stringResource(R.string.driving_home_location_aged, location.headline.resolve(), it.resolve()) }
            ?: stringResource(R.string.driving_home_location, location.headline.resolve()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        location.caveats.forEach { Text(stringResource(R.string.driving_home_bullet, it.resolve()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (a.confidence == DrivingConfidence.Unknown && location.remediation != null && active != null) {
            DegradedBanner(message = stringResource(R.string.driving_home_cirava_can_t_see_movement), detail = (location.detail ?: location.headline).resolve())
        }
        Text(DrivingCopy.OBSERVATION_LIMIT.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (active != null && state.preferences.distractionAwareness) {
            HorizontalDivider()
            Text(stringResource(R.string.driving_home_phone_use), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(DrivingCopy.interactions(active).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(DrivingCopy.INTERACTION_CAVEAT.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (state.recent.isNotEmpty()) {
            HorizontalDivider()
            Text(stringResource(R.string.driving_home_recent), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            state.recent.forEach { Text(DrivingCopy.sessionSummary(it, state.now).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(stringResource(R.string.driving_home_kept_for_7_days_on_this_phone_as_a_summa), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            when {
                !state.reachesOtherPhones -> DrivingCopy.REMOTE_LIMITATION.resolve()
                state.share != null -> DrivingCopy.sharedLine(state.shareCircleName).resolve()
                else -> DrivingCopy.PRIVATE_LINE.resolve()
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
