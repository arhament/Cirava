package com.cirava.app.features.map

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
import com.cirava.app.core.design.component.FreshnessBadge
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.features.location.LocationCopy
import com.cirava.app.features.location.LocationHost
import com.cirava.app.features.location.PermissionResult
import com.cirava.app.features.location.publicationLine
import com.cirava.app.features.place.PlaceCopy
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The spatial surface. The canvas is Google's; every mark on it is Cirava's, built by
 * `MapPresenter` from the same truth the location screen shows — so the map can never
 * claim more than that screen would.
 *
 * Below the canvas is the non-map equivalent of everything on it and everything
 * deliberately *not* on it: this device's state and what it is publishing, the people
 * in scope (drawn, with their freshness; hidden, with the one reason the viewer may
 * know), and the saved places. TalkBack never depends on the canvas, and a build
 * without a key loses only the tiles.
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
    onOpenSearch: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Trips and turn-by-turn (Phase 14). Null on a stack without them: no route, no trip section. */
    trip: com.cirava.app.features.navigation.TripHost? = null,
    onOpenNavigation: (() -> Unit)? = null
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
    // The canvas is recreated with the screen; its "loaded" fact is the screen's to report.
    DisposableEffect(map) { onDispose { map.mapLoaded(false) } }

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

    val tripUi = trip?.state?.collectAsStateWithLifecycle()
    MapScreenContent(
        state = state,
        trip = trip,
        tripUi = tripUi?.value,
        onOpenNavigation = onOpenNavigation,
        onBack = onBack,
        onOpenPlaces = onOpenPlaces,
        onOpenSearch = onOpenSearch,
        onRemediate = onRemediate,
        onUserMovedCamera = map::onUserMovedCamera,
        onRecenter = map::recenter,
        onShowEveryone = map::showEveryone,
        onFocus = map::focus,
        onSelect = map::select,
        onSetScope = map::setScope,
        onLoaded = { map.mapLoaded(true) },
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
    onOpenSearch: (() -> Unit)?,
    onRemediate: (LocationRemediation) -> Unit,
    onUserMovedCamera: (MapViewport) -> Unit,
    onRecenter: () -> Unit,
    onShowEveryone: () -> Unit,
    onFocus: (String) -> Unit,
    onSelect: (String?) -> Unit,
    onSetScope: (MapScope) -> Unit,
    onLoaded: () -> Unit,
    onPick: (Coordinate) -> Unit,
    onCancelPick: () -> Unit,
    modifier: Modifier = Modifier,
    renderCanvas: Boolean = true,
    now: Instant = Instant.now(),
    trip: com.cirava.app.features.navigation.TripHost? = null,
    tripUi: com.cirava.app.features.navigation.TripUi? = null,
    onOpenNavigation: (() -> Unit)? = null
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

            if (state.hasBackend && state.circles.isNotEmpty()) {
                ScopeChips(state, onSetScope)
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
                    Text(MapCopy.NOT_CONFIGURED_TITLE, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(MapCopy.NOT_CONFIGURED_BODY, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                MapAvailability.Available -> MapCanvas(state, renderCanvas, onUserMovedCamera, onSelect, onPick, onLoaded, onRecenter, onShowEveryone, trip?.routeShape.orEmpty())
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
            ) {
                state.note?.let { Text(MapCopy.note(it, now), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.note")) }
                tripUi?.let { ui ->
                    com.cirava.app.features.navigation.TripSection(
                        ui = ui,
                        onChoose = { trip?.choose(it) },
                        onStart = { trip?.start() },
                        onStartGuidance = { trip?.startGuidance(); onOpenNavigation?.invoke() },
                        onStopGuidance = { trip?.stopGuidance() },
                        onCancel = { trip?.cancel() },
                        onClear = { trip?.clear() },
                        onOverview = onShowEveryone,
                        onToggleAudience = { trip?.toggleAudience(it) },
                        onWatchArrival = { trip?.watchArrival() },
                        now = now
                    )
                }
                state.selected?.let { marker ->
                    SelectedCard(
                        marker,
                        onClear = { onSelect(null) },
                        onRouteHere = if (trip != null && tripUi?.routingAvailable == true && tripUi.snapshot.trip == null) {
                            { trip.plan(com.cirava.app.features.map.destinationOf(marker)) }
                        } else null
                    )
                }
                OwnCard(state, now, onRemediate, onSaveHere = { state.own.coordinate?.let(onPick) })
                PeopleSection(state, onFocus, onBack)
                PlacesSection(state, onFocus, onOpenSearch)
            }
        }
    }
}

@Composable
private fun ScopeChips(state: MapScreenState, onSetScope: (MapScope) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg),
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
    ) {
        FilterChip(selected = state.scope == MapScope.Everyone, onClick = { onSetScope(MapScope.Everyone) }, label = { Text("Everyone") }, modifier = Modifier.testTag("map.scope.everyone"))
        state.circles.forEach { c ->
            FilterChip(
                selected = (state.scope as? MapScope.Circle)?.id == c.id,
                onClick = { onSetScope(MapScope.Circle(c.id)) },
                label = { Text(c.name) },
                modifier = Modifier.testTag("map.scope.${c.id.value}")
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.MapCanvas(
    state: MapScreenState,
    renderCanvas: Boolean,
    onUserMovedCamera: (MapViewport) -> Unit,
    onSelect: (String?) -> Unit,
    onPick: (Coordinate) -> Unit,
    onLoaded: () -> Unit,
    onRecenter: () -> Unit,
    onShowEveryone: () -> Unit,
    routeShape: List<Coordinate> = emptyList()
) {
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        if (renderCanvas) {
            CiravaGoogleMap(
                markers = state.markers,
                camera = state.camera,
                routeShape = routeShape,
                onUserMovedCamera = onUserMovedCamera,
                onSelect = { onSelect(it) },
                onLongPress = onPick,
                onLoaded = onLoaded,
                modifier = Modifier.fillMaxSize()
            )
        }
        if (!state.mapLoaded) {
            // A calm cover until the first frame; after a while, an honest note — never a fake progress.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { delay(SLOW_AFTER_MILLIS); slow = true }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.92f), modifier = Modifier.fillMaxSize()) {
                CiravaStateContainer {
                    CircularProgressIndicator()
                    Text(MapCopy.LOADING, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (slow) Text(MapCopy.SLOW, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Column(
            modifier = Modifier.align(Alignment.BottomEnd).padding(CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs),
            horizontalAlignment = Alignment.End
        ) {
            if (!state.followsUser) FilledTonalButton(onClick = onRecenter, modifier = Modifier.testTag("map.recenter")) { Text("Recenter") }
            if (state.memberCount > 0) FilledTonalButton(onClick = onShowEveryone, modifier = Modifier.testTag("map.everyone")) { Text("Everyone") }
            (state.camera as? com.cirava.app.domain.map.CameraTarget.Point)?.let { p ->
                FilledTonalButton(onClick = { onPick(p.viewport.center) }) {
                    Text(if (state.pickTarget == null) "Save this spot" else "Here")
                }
            }
        }
    }
}

@Composable
private fun SelectedCard(marker: MapMarker, onClear: () -> Unit, onRouteHere: (() -> Unit)? = null) {
    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(marker.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(marker.accessibleDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            onRouteHere?.let { route ->
                TextButton(onClick = route, modifier = Modifier.testTag("map.routehere")) { Text("Route here") }
            }
            TextButton(onClick = onClear) { Text("Close") }
        }
    }
}

/** This device: the location truth (with the location screen's remediations) and what is being published. */
@Composable
private fun OwnCard(state: MapScreenState, now: Instant, onRemediate: (LocationRemediation) -> Unit, onSaveHere: () -> Unit) {
    val p = state.own
    val time = remember { DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()) }
    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(p.headline, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            p.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            p.caveats.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            // The own marker in words — the accessible twin of what the canvas draws (docs/adr/0013 §8).
            state.markers.firstOrNull { it.kind == MarkerKind.OwnLocation }?.let {
                Text(it.accessibleDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.own.marker"))
            }
            if (state.hasBackend) {
                Text(publicationLine(state.publication, now, time), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.publication"))
            }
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

@Composable
private fun PeopleSection(state: MapScreenState, onFocus: (String) -> Unit, onOpenCircles: () -> Unit) {
    Text("On this map", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
    val people = state.markers.filter { it.kind == MarkerKind.Member }
    when {
        // Whoever is known is listed first; the explanations below are only for an absence.
        people.isNotEmpty() || state.hidden.isNotEmpty() -> {
            people.forEach { m -> PersonRow(m, onFocus) }
            state.hidden.forEach { h ->
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(h.account.value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(h.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.hidden.${h.account.value}"))
                    }
                }
            }
        }
        !state.hasBackend -> Text(MapCopy.NO_BACKEND, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.circles.isEmpty() -> {
            Text(MapCopy.NO_CIRCLES, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onOpenCircles) { Text("Go to circles") }
        }
        else -> Text(
            MapCopy.nobodyInScope(state.scope, state.circles),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("map.nobody")
        )
    }
}

@Composable
private fun PersonRow(m: MapMarker, onFocus: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onFocus(m.id) }.padding(vertical = CiravaSpacing.xs).semantics { contentDescription = m.accessibleDescription },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(m.account?.value ?: m.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(m.accessibleDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        m.freshness?.let { FreshnessBadge(freshness = it, ageLabel = m.ageLabel ?: "") }
    }
}

@Composable
private fun PlacesSection(state: MapScreenState, onFocus: (String) -> Unit, onOpenSearch: (() -> Unit)?) {
    val places = state.markers.filter { it.kind == MarkerKind.Place }
    Text("Saved places", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
    if (places.isEmpty() && state.own.coordinate == null) {
        Text("Nothing yet — no position and no saved places.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else if (places.isEmpty()) {
        Text(
            if (onOpenSearch != null) "No saved places yet. Search for one, or save a spot on the map." else "No saved places yet. Save a spot on the map, or your position.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    places.forEach { p ->
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onFocus(p.id) }.padding(vertical = CiravaSpacing.xs).semantics { contentDescription = p.accessibleDescription },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(p.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(p.accessibleDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (onOpenSearch != null) TextButton(onClick = onOpenSearch, modifier = Modifier.testTag("map.search")) { Text("Search for a place") }
}

private const val SLOW_AFTER_MILLIS = 8_000L

/**
 * A marker turned into a destination. A place keeps its identity; a person's marker keeps
 * the moment their position was captured, so the trip can say how old it is rather than
 * routing to a stale point as though it were current (docs/adr/0043).
 */
internal fun destinationOf(marker: MapMarker): com.cirava.app.domain.navigation.NavigationDestination {
    val account = marker.account
    return when {
        account != null -> com.cirava.app.domain.navigation.NavigationDestination.ofMember(
            member = account,
            coordinate = marker.coordinate,
            capturedAt = marker.capturedAt ?: java.time.Instant.now(),
            label = account.value
        )
        marker.placeId != null -> com.cirava.app.domain.navigation.NavigationDestination(
            label = marker.label.substringBefore(" ·"),
            coordinate = marker.coordinate,
            source = com.cirava.app.domain.navigation.DestinationSource.SavedPlace,
            placeId = marker.placeId!!.value
        )
        else -> com.cirava.app.domain.navigation.NavigationDestination.atPoint(marker.coordinate, marker.label.substringBefore(" ·"))
    }
}
