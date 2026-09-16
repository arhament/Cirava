package com.cirava.app.features.map

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.features.location.LocationCopy
import com.cirava.app.features.location.LocationHost
import com.cirava.app.features.location.PermissionResult
import com.cirava.app.features.place.PlaceCopy

/**
 * The spatial surface. The canvas is Google's; every mark on it is Cirava's, built by
 * `MapPresenter` from the same truth the location screen shows — so the map can never
 * claim more than that screen would.
 *
 * Below the canvas is the non-map equivalent of everything on it: the current-location
 * truth (with the same remediations as the location screen), the selected marker in
 * words, and a list of every marker with its accessible description. TalkBack never
 * depends on the canvas.
 *
 * Collection follows this screen exactly as it follows the location screen, through
 * the same [LocationHost]; the "Show my location" button is the tap that starts it.
 */
@Composable
fun MapScreen(
    map: MapHost,
    location: LocationHost,
    onBack: () -> Unit,
    onOpenPlaces: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by map.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current

    SecureWindow()
    LifecycleStartEffect(location) {
        location.screenStarted()
        onStopOrDispose { location.screenStopped() }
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
    val onRemediate: (LocationRemediation) -> Unit = { remediation ->
        when (remediation) {
            LocationRemediation.RequestPermission -> {
                location.startCollecting()
                permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            LocationRemediation.OpenAppSettings -> runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }
            LocationRemediation.OpenLocationSettings -> runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            LocationRemediation.StartCollecting -> location.startCollecting()
            LocationRemediation.StopCollecting -> location.stopCollecting()
        }
    }

    MapScreenContent(
        state = state,
        onBack = onBack,
        onOpenPlaces = onOpenPlaces,
        onRemediate = onRemediate,
        onUserMovedCamera = map::onUserMovedCamera,
        onRecenter = map::recenter,
        onSelect = map::select,
        onPick = map::pick,
        onCancelPick = map::cancelPick,
        modifier = modifier
    )
}

/** Pure rendering; tests and previews drive every state without Google services. */
@Composable
fun MapScreenContent(
    state: MapScreenState,
    onBack: () -> Unit,
    onOpenPlaces: () -> Unit,
    onRemediate: (LocationRemediation) -> Unit,
    onUserMovedCamera: (MapViewport) -> Unit,
    onRecenter: () -> Unit,
    onSelect: (String?) -> Unit,
    onPick: (Coordinate) -> Unit,
    onCancelPick: () -> Unit,
    modifier: Modifier = Modifier,
    renderCanvas: Boolean = true
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("Circles") }
                Text("Map", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenPlaces) { Text("Places") }
            }

            state.pickTarget?.let { target ->
                DegradedBanner(
                    message = "Choose the new spot for “${target.placeName}”",
                    detail = "Long-press the map, or use “Here” for the centre of the view.",
                    actionLabel = "Cancel",
                    onAction = onCancelPick
                )
            }
            PlaceCopy.storeStatus(state.storeStatus)?.let { (message, detail) -> DegradedBanner(message = message, detail = detail) }

            when (state.availability) {
                MapAvailability.NotConfigured -> CiravaStateContainer(modifier = Modifier.weight(1f)) {
                    Text("Map isn't configured on this build", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "No Maps key was provided when this build was made, so no map is loaded. Your location and saved places still work below.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAvailability.Available -> Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (renderCanvas) {
                        CiravaGoogleMap(
                            markers = state.markers,
                            viewport = state.viewport,
                            followsUser = state.followsUser,
                            onUserMovedCamera = onUserMovedCamera,
                            onSelect = { onSelect(it) },
                            onLongPress = onPick,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Column(
                        modifier = Modifier.align(Alignment.BottomEnd).padding(CiravaSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs),
                        horizontalAlignment = Alignment.End
                    ) {
                        if (!state.followsUser) FilledTonalButton(onClick = onRecenter) { Text("Recenter") }
                        FilledTonalButton(onClick = { onPick(state.viewport.center) }) {
                            Text(if (state.pickTarget == null) "Save this spot" else "Here")
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
            ) {
                state.selected?.let { SelectedCard(it, onClear = { onSelect(null) }) }
                OwnLocationCard(state, onRemediate, onSaveHere = { state.own.coordinate?.let(onPick) })
                Text("On this map", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                if (state.markers.isEmpty()) {
                    Text("Nothing yet — no position and no saved places.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.markers.forEach { marker ->
                    Text(
                        marker.accessibleDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { contentDescription = marker.accessibleDescription }
                    )
                }
                Text(
                    "Other people appear here only when they have chosen to share with you — none can yet, because there is no Cirava service.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SelectedCard(marker: MapMarker, onClear: () -> Unit) {
    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(marker.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(marker.accessibleDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onClear) { Text("Close") }
        }
    }
}

@Composable
private fun OwnLocationCard(state: MapScreenState, onRemediate: (LocationRemediation) -> Unit, onSaveHere: () -> Unit) {
    val p = state.own
    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(p.headline, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            p.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            p.caveats.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                p.remediation?.let { r ->
                    val label = when (r) {
                        LocationRemediation.StartCollecting -> "Show my location"
                        LocationRemediation.StopCollecting -> "Hide my location"
                        else -> LocationCopy.remediation(r)
                    }
                    when (r) {
                        LocationRemediation.StopCollecting -> OutlinedButton(onClick = { onRemediate(r) }) { Text(label) }
                        else -> Button(onClick = { onRemediate(r) }) { Text(label) }
                    }
                }
                // The non-map way to make a place, and the only way on a build without a key.
                if (p.coordinate != null) {
                    OutlinedButton(onClick = onSaveHere) {
                        Text(if (state.pickTarget == null) "Save here as a place" else "Move it to my position")
                    }
                }
            }
        }
    }
}
