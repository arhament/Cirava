package com.cirava.app.features.map

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaIcons
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.ActionPill
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.FreshnessBadge
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.core.design.component.RoundIconButton
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.core.design.component.SectionHeader
import com.cirava.app.core.design.component.SheetHandle
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.features.location.ActivityCopy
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
 * The spatial surface, and Cirava's home. The canvas is Google's; every mark on it is
 * Cirava's, built by `MapPresenter` from the same truth the location screen shows — so the
 * map can never claim more than that screen would.
 *
 * The sheet over the map is the non-map equivalent of everything on it and everything
 * deliberately *not* on it: the people in scope (drawn, with their freshness; hidden, with
 * the one reason the viewer may know), this device's state and what it is publishing, and
 * the saved places. TalkBack never depends on the canvas, and a build without a key loses
 * only the tiles.
 *
 * Collection follows this screen exactly as it follows the location screen, through the
 * same [LocationHost]; the "Show my location" button is the tap that starts it.
 */
@Composable
fun MapScreen(
    map: MapHost,
    location: LocationHost,
    onOpenCircles: () -> Unit,
    onOpenPlaces: () -> Unit,
    onOpenSearch: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Trips and turn-by-turn (Phase 14). Null on a stack without them: no route, no trip section. */
    trip: com.cirava.app.features.navigation.TripHost? = null,
    onOpenNavigation: (() -> Unit)? = null,
    /** The names this person gave others (messaging labels). Anyone unnamed shows a short id. */
    names: Map<AccountId, String> = emptyMap(),
    onCheckIn: (() -> Unit)? = null,
    onOpenSafety: (() -> Unit)? = null,
    /** The person's own sharing (2026-11-28): drives the map's invitation to set it up. */
    sharing: com.cirava.app.features.location.CloudSharingHost? = null,
    onOpenShareSetup: (() -> Unit)? = null,
    /** Opens one person's screen (2026-11-28): from their row or their selected pin. */
    onOpenPerson: ((AccountId) -> Unit)? = null
) {
    val state by map.state.collectAsStateWithLifecycle()
    val addresses by map.addresses.collectAsStateWithLifecycle()
    val sharingUi = sharing?.ui?.collectAsStateWithLifecycle()?.value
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
        state = state.withNames(names),
        trip = trip,
        tripUi = tripUi?.value,
        onOpenNavigation = onOpenNavigation,
        onOpenCircles = onOpenCircles,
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
        onCheckIn = onCheckIn,
        onOpenSafety = onOpenSafety,
        shareInvite = onOpenShareSetup != null && sharingUi != null && shouldInviteToShare(sharingUi),
        onOpenShareSetup = onOpenShareSetup,
        onOpenPerson = onOpenPerson,
        addresses = addresses,
        modifier = modifier
    )
}

/** Pure rendering; tests and previews drive every state without Google services. */
@Composable
fun MapScreenContent(
    state: MapScreenState,
    onOpenCircles: () -> Unit,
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
    onOpenNavigation: (() -> Unit)? = null,
    onCheckIn: (() -> Unit)? = null,
    onOpenSafety: (() -> Unit)? = null,
    /** Hands a destination to the phone's maps app for turn-by-turn. Replaceable in tests. */
    openDirections: (Coordinate, String?) -> Unit = com.cirava.app.core.navigation.rememberOpenDirections(),
    /** The person shares with nobody yet but could: the sheet opens with the way to start (2026-11-28). */
    shareInvite: Boolean = false,
    onOpenShareSetup: (() -> Unit)? = null,
    onOpenPerson: ((AccountId) -> Unit)? = null,
    /** Short addresses per person marker id (2026-11-29). */
    addresses: Map<String, String> = emptyMap()
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val peek = maxHeight * PEEK_FRACTION
        val full = maxHeight * FULL_FRACTION
        var expanded by rememberSaveable { mutableStateOf(false) }
        val sheetDescription = stringResource(R.string.map_sheet_description)
        val sheetExpanded = stringResource(R.string.map_sheet_expanded)
        val sheetCollapsed = stringResource(R.string.map_sheet_collapsed)
        // Reduced motion (Android's "Remove animations"): the sheet jumps rather than slides.
        val sheetHeight by animateDpAsState(
            if (expanded) full else peek,
            animationSpec = androidx.compose.animation.core.tween(com.cirava.app.core.design.motionDuration(com.cirava.app.core.design.CiravaMotion.EXPRESSIVE_MILLIS)),
            label = "sheet"
        )
        // A clear gap above the sheet: controls must never sit under its rounded edge or shadow.
        val aboveSheet = sheetHeight + CiravaSpacing.md

        when (state.availability) {
            MapAvailability.NotConfigured -> Box(
                modifier = Modifier.fillMaxWidth().height(maxHeight - sheetHeight + SHEET_CORNER)
                    .padding(bottom = SHEET_CORNER).statusBarsPadding().padding(top = 64.dp)
            ) {
                CiravaStateContainer {
                    Text(MapCopy.NOT_CONFIGURED_TITLE.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(MapCopy.NOT_CONFIGURED_BODY.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            MapAvailability.Available -> MapCanvas(
                state, renderCanvas, onUserMovedCamera, onSelect, onPick, onLoaded,
                routeShape = trip?.routeShape.orEmpty(),
                contentPadding = PaddingValues(bottom = sheetHeight - SHEET_CORNER),
                modifier = Modifier.fillMaxSize()
            )
        }

        // Top: whose map this is, and the places list.
        Column(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = CiravaSpacing.md, vertical = CiravaSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                if (state.hasBackend && state.circles.isNotEmpty()) {
                    ScopeSwitcher(state, onSetScope, onOpenCircles, modifier = Modifier.weight(1f, fill = false))
                } else {
                    ActionPill(text = stringResource(R.string.map_circles), icon = CiravaIcons.Group, onClick = onOpenCircles)
                }
                Spacer(Modifier.weight(1f))
                ActionPill(text = stringResource(R.string.map_places), icon = Icons.Filled.Place, onClick = onOpenPlaces)
            }
            state.pickTarget?.let { target ->
                DegradedBanner(
                    message = stringResource(R.string.map_choose_new_spot, target.placeName),
                    detail = stringResource(R.string.map_long_press_the_map_or_use_here_for_the_c),
                    actionLabel = stringResource(R.string.map_cancel),
                    onAction = onCancelPick
                )
            }
            PlaceCopy.storeStatus(state.storeStatus)?.let { (message, detail) -> DegradedBanner(message = message.resolve(), detail = detail.resolve()) }
        }

        // Just above the sheet: the safety shortcuts on the left, the camera on the right.
        Row(
            modifier = Modifier.align(Alignment.BottomStart).padding(start = CiravaSpacing.md, bottom = aboveSheet),
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
        ) {
            onCheckIn?.let { ActionPill(text = stringResource(R.string.map_check_in), icon = Icons.Filled.Check, onClick = it, modifier = Modifier.testTag("map.checkin")) }
            onOpenSafety?.let {
                ActionPill(
                    text = stringResource(R.string.map_safety),
                    icon = CiravaIcons.Shield,
                    onClick = it,
                    container = MaterialTheme.colorScheme.tertiary,
                    content = MaterialTheme.colorScheme.onTertiary,
                    modifier = Modifier.testTag("map.safety")
                )
            }
        }
        if (state.availability == MapAvailability.Available) {
            Column(
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = CiravaSpacing.md, bottom = aboveSheet),
                verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
                horizontalAlignment = Alignment.End
            ) {
                (state.camera as? com.cirava.app.domain.map.CameraTarget.Point)?.let { p ->
                    if (state.pickTarget == null) {
                        RoundIconButton(Icons.Filled.Add, stringResource(R.string.map_save_this_spot), onClick = { onPick(p.viewport.center) })
                    } else {
                        ActionPill(text = stringResource(R.string.map_here), onClick = { onPick(p.viewport.center) })
                    }
                }
                if (state.memberCount > 0) RoundIconButton(CiravaIcons.Group, stringResource(R.string.map_everyone), onClick = onShowEveryone, modifier = Modifier.testTag("map.everyone"))
                if (!state.followsUser) RoundIconButton(CiravaIcons.MyLocation, stringResource(R.string.map_recenter), onClick = onRecenter, modifier = Modifier.testTag("map.recenter"))
            }
        }

        // The sheet: people first, because people are what this app is for.
        Surface(
            shape = RoundedCornerShape(topStart = SHEET_CORNER, topEnd = SHEET_CORNER),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 12.dp,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(sheetHeight)
        ) {
            Column {
                var drag by remember { mutableFloatStateOf(0f) }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { drag += it },
                            onDragStarted = { drag = 0f },
                            onDragStopped = {
                                if (drag < -DRAG_THRESHOLD) expanded = true
                                if (drag > DRAG_THRESHOLD) expanded = false
                            }
                        )
                        .clickable { expanded = !expanded }
                        .semantics {
                            contentDescription = sheetDescription
                            stateDescription = if (expanded) sheetExpanded else sheetCollapsed
                        }
                        .testTag("map.sheet.handle"),
                    contentAlignment = Alignment.Center
                ) { SheetHandle() }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = CiravaSpacing.md, end = CiravaSpacing.md, bottom = CiravaSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)
                ) {
                    if (shareInvite && onOpenShareSetup != null) ShareInviteCard(onOpenShareSetup)
                    state.note?.let { Text(MapCopy.note(it, now).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.note")) }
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
                        val markerName = marker.name.resolve()
                        val person = marker.account?.takeIf { marker.kind == MarkerKind.Member }
                        // A person's pin opens their screen; Route here lives there, not on the main map (2026-11-28).
                        if (person != null && onOpenPerson != null) SelectedCard(
                            marker,
                            onClear = { onSelect(null) },
                            onView = { onOpenPerson(person) }
                        ) else if (marker.kind == MarkerKind.OwnLocation) SelectedCard(marker, onClear = { onSelect(null) })
                        else SelectedCard(
                            marker,
                            onClear = { onSelect(null) },
                            // Real turn-by-turn from where the phone is, in the phone's maps app. It used
                            // to plan through the server's Routes API, which production has no key for:
                            // every tap answered 503 and nothing happened.
                            onRouteHere = { openDirections(marker.coordinate, markerName) },
                            // Cirava's own trip — an ETA the circle can follow — where routing is set up.
                            onShareTrip = if (trip != null && tripUi?.routingAvailable == true && tripUi.snapshot.trip == null) {
                                { trip.plan(com.cirava.app.features.map.destinationOf(marker, markerName)) }
                            } else null
                        )
                    }
                    PeopleSection(state, now, onFocus, onOpenCircles, onOpenPerson, addresses)
                    OwnCard(state, now, onRemediate, onSaveHere = { state.own.coordinate?.let(onPick) })
                    PlacesSection(state, onFocus, onOpenSearch)
                }
            }
        }
    }
}

/**
 * When the map invites the person to share (2026-11-28): they share with nobody, or have paused, and there is
 * somebody in their circles they could share with. Never when they already share with someone.
 */
internal fun shouldInviteToShare(ui: com.cirava.app.features.location.CloudSharingUi): Boolean =
    ui.available && ui.shareable.isNotEmpty() && (!ui.enabled || ui.given.isEmpty())

@Composable
private fun ShareInviteCard(onOpen: () -> Unit) {
    androidx.compose.material3.Card(
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth().testTag("map.shareInvite")
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(CiravaSpacing.md), horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
            androidx.compose.material3.Icon(CiravaIcons.MyLocation, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.map_share_invite_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(stringResource(R.string.map_share_invite_body), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            androidx.compose.material3.Button(onClick = onOpen, modifier = Modifier.testTag("map.shareInvite.open")) { Text(stringResource(R.string.map_share_invite_button)) }
        }
    }
}

/** The pill at the top: whose locations the map shows, and a way to the circles themselves. */
@Composable
private fun ScopeSwitcher(state: MapScreenState, onSetScope: (MapScope) -> Unit, onOpenCircles: () -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val current = when (val scope = state.scope) {
        MapScope.Everyone -> stringResource(R.string.map_everyone)
        is MapScope.Circle -> state.circles.firstOrNull { it.id == scope.id }?.name ?: stringResource(R.string.map_everyone)
    }
    val scopeDescription = stringResource(R.string.map_scope_description, current)
    Box(modifier = modifier) {
        ActionPill(
            text = current,
            icon = CiravaIcons.Group,
            trailingIcon = Icons.Filled.ArrowDropDown,
            onClick = { open = true },
            modifier = Modifier.testTag("map.scope").semantics { contentDescription = scopeDescription }
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.map_everyone)) },
                onClick = { open = false; onSetScope(MapScope.Everyone) },
                trailingIcon = { if (state.scope == MapScope.Everyone) Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.map_selected)) },
                modifier = Modifier.testTag("map.scope.everyone")
            )
            state.circles.forEach { c ->
                val selected = (state.scope as? MapScope.Circle)?.id == c.id
                DropdownMenuItem(
                    text = { Text(c.name) },
                    onClick = { open = false; onSetScope(MapScope.Circle(c.id)) },
                    trailingIcon = { if (selected) Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.map_selected)) },
                    modifier = Modifier.testTag("map.scope.${c.id.value}")
                )
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(stringResource(R.string.map_manage_circles)) }, onClick = { open = false; onOpenCircles() })
        }
    }
}

@Composable
private fun MapCanvas(
    state: MapScreenState,
    renderCanvas: Boolean,
    onUserMovedCamera: (MapViewport) -> Unit,
    onSelect: (String?) -> Unit,
    onPick: (Coordinate) -> Unit,
    onLoaded: () -> Unit,
    routeShape: List<Coordinate>,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier
) {
    // People at one spot that zooming cannot part are offered by name (2026-11-29).
    var choosing by remember { mutableStateOf<List<String>?>(null) }
    choosing?.let { ids ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { choosing = null },
            title = { Text(stringResource(R.string.map_group_choose)) },
            text = {
                Column {
                    ids.mapNotNull { id -> state.markers.firstOrNull { it.id == id } }.forEach { m ->
                        TextButton(onClick = { choosing = null; onSelect(m.id) }, modifier = Modifier.fillMaxWidth().testTag("map.group." + m.id)) {
                            Text(m.name.resolve(), modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choosing = null }) { Text(stringResource(R.string.map_close)) } }
        )
    }
    Box(modifier = modifier) {
        if (renderCanvas) {
            CiravaGoogleMap(
                markers = state.markers,
                camera = state.camera,
                routeShape = routeShape,
                onUserMovedCamera = onUserMovedCamera,
                onSelect = { onSelect(it) },
                onLongPress = onPick,
                onLoaded = onLoaded,
                contentPadding = contentPadding,
                modifier = Modifier.fillMaxSize(),
                onChooseFromGroup = { choosing = it }
            )
        }
        if (!state.mapLoaded) {
            // A calm cover until the first frame; after a while, an honest note — never a fake progress.
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { delay(SLOW_AFTER_MILLIS); slow = true }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.92f), modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.padding(contentPadding)) {
                    CiravaStateContainer {
                        CircularProgressIndicator()
                        Text(MapCopy.LOADING.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (slow) Text(MapCopy.SLOW.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedCard(marker: MapMarker, onClear: () -> Unit, onRouteHere: (() -> Unit)? = null, onShareTrip: (() -> Unit)? = null, onView: (() -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(CiravaSpacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(marker.label.resolve(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                Text(marker.accessibleDescription.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            onView?.let { view ->
                TextButton(onClick = view, modifier = Modifier.testTag("map.viewperson")) { Text(stringResource(R.string.map_view_person, marker.name.resolve())) }
            }
            onRouteHere?.let { route ->
                TextButton(onClick = route, modifier = Modifier.testTag("map.routehere")) { Text(stringResource(R.string.map_route_here)) }
            }
            onShareTrip?.let { share ->
                TextButton(onClick = share, modifier = Modifier.testTag("map.sharetrip")) { Text(stringResource(R.string.map_share_trip)) }
            }
            TextButton(onClick = onClear) { Text(stringResource(R.string.map_close)) }
        }
    }
}

/** This device: the location truth (with the location screen's remediations) and what is being published. */
@Composable
private fun OwnCard(state: MapScreenState, now: Instant, onRemediate: (LocationRemediation) -> Unit, onSaveHere: () -> Unit) {
    val p = state.own
    val time = remember { com.cirava.app.core.design.component.PhoneClock.shortTime().withZone(ZoneId.systemDefault()) }
    SectionHeader(stringResource(R.string.map_you))
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
                Surface(shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(CiravaIcons.MyLocation, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(22.dp))
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(p.headline.resolve(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                    p.detail?.let { Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                p.freshness?.let { FreshnessBadge(freshness = it, ageLabel = p.ageLabel?.resolve() ?: "") }
            }
            p.caveats.forEach { Text(it.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            // The own marker in words — the accessible twin of what the canvas draws (docs/adr/0013 §8).
            state.markers.firstOrNull { it.kind == MarkerKind.OwnLocation }?.let {
                Text(it.accessibleDescription.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.own.marker"))
            }
            if (state.hasBackend) {
                Text(publicationLine(state.publication, now, time).resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.publication"))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), modifier = Modifier.padding(top = CiravaSpacing.xs)) {
                p.remediation?.let { r ->
                    val label = when (r) {
                        LocationRemediation.StartCollecting -> stringResource(R.string.map_show_my_location)
                        LocationRemediation.StopCollecting -> stringResource(R.string.map_hide_my_location)
                        else -> LocationCopy.remediation(r).resolve()
                    }
                    when (r) {
                        LocationRemediation.StopCollecting -> OutlinedButton(onClick = { onRemediate(r) }) { Text(label) }
                        else -> Button(onClick = { onRemediate(r) }) { Text(label) }
                    }
                }
                // The non-map way to make a place, and the only way on a build without a key.
                if (p.coordinate != null) {
                    OutlinedButton(onClick = onSaveHere) {
                        Text(if (state.pickTarget == null) stringResource(R.string.map_save_here_as_a_place) else stringResource(R.string.map_move_it_to_my_position))
                    }
                }
            }
        }
    }
}

@Composable
private fun PeopleSection(state: MapScreenState, now: Instant, onFocus: (String) -> Unit, onOpenCircles: () -> Unit, onOpenPerson: ((AccountId) -> Unit)? = null, addresses: Map<String, String> = emptyMap()) {
    SectionHeader(stringResource(R.string.map_on_this_map))
    val people = state.markers.filter { it.kind == MarkerKind.Member }
    when {
        // Whoever is known is listed first; the explanations below are only for an absence.
        people.isNotEmpty() || state.hidden.isNotEmpty() -> {
            people.forEach { m -> PersonRow(m, now, onFocus, place = placeAt(m, state.markers)?.label?.resolve(), address = addresses[m.id], onOpen = m.account?.let { a -> onOpenPerson?.let { open -> { open(a) } } }) }
            state.hidden.forEach { h ->
                val name = state.nameOf(h.account)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
                ) {
                    PersonAvatar(name = name, key = h.account.value, dimmed = true)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(h.description.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.hidden.${h.account.value}"))
                    }
                }
            }
        }
        !state.hasBackend -> Text(MapCopy.NO_BACKEND.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.circles.isEmpty() -> {
            Text(MapCopy.NO_CIRCLES.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onOpenCircles) { Text(stringResource(R.string.map_go_to_circles)) }
        }
        else -> Text(
            MapCopy.nobodyInScope(state.scope, state.circles).resolve(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("map.nobody")
        )
    }
}

@Composable
private fun PersonRow(m: MapMarker, now: Instant, onFocus: (String) -> Unit, place: String? = null, onOpen: (() -> Unit)? = null, address: String? = null) {
    val name = m.name.resolve()
    val personDescription = m.accessibleDescription.resolve()
    // Where they are, when it is a place this viewer knows; then what they are doing; otherwise that the position is theirs to give.
    val status = place?.let { stringResource(R.string.person_at_place, it) } ?: address?.let { stringResource(R.string.person_near, it) }
        ?: ActivityCopy.labelAt(m.activity, now)?.resolve() ?: stringResource(R.string.map_sharing_with_you)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Tapping a person opens their screen (2026-11-28); without one, it centres the map on them as before.
            // Also selects and centres them on the main map, so Back returns to them there (2026-11-29).
            .clickable { onFocus(m.id); onOpen?.invoke() }
            .testTag("map.person.${m.account?.value ?: m.id}")
            .padding(vertical = CiravaSpacing.sm)
            .semantics { contentDescription = personDescription },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        PersonAvatar(name = name, key = m.account?.value ?: m.id, freshness = m.freshness)
        Column(modifier = Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End) {
            m.freshness?.let { FreshnessBadge(freshness = it, ageLabel = m.ageLabel?.resolve() ?: "") }
            m.battery?.let { b -> Text(batteryLabel(b), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("map.battery.${m.account?.value}")) }
        }
    }
}

/** "84%", with a bolt while charging (2026-11-29). */
@Composable
internal fun batteryLabel(b: com.cirava.app.domain.map.BatteryReading): String =
    if (b.charging == true) stringResource(R.string.battery_charging, b.percent) else stringResource(R.string.battery_percent, b.percent)

@Composable
private fun PlacesSection(state: MapScreenState, onFocus: (String) -> Unit, onOpenSearch: (() -> Unit)?) {
    val places = state.markers.filter { it.kind == MarkerKind.Place }
    SectionHeader(stringResource(R.string.map_saved_places)) {
        if (onOpenSearch != null) {
            TextButton(onClick = onOpenSearch, modifier = Modifier.testTag("map.search")) {
                Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(CiravaSpacing.xs))
                Text(stringResource(R.string.map_search_for_a_place))
            }
        }
    }
    if (places.isEmpty() && state.own.coordinate == null) {
        Text(stringResource(R.string.map_nothing_yet_no_position_and_no_saved_pla), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else if (places.isEmpty()) {
        Text(
            if (onOpenSearch != null) stringResource(R.string.map_no_saved_places_yet_search_for_one_or_sa) else stringResource(R.string.map_no_saved_places_yet_save_a_spot_on_the_m),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    places.forEach { p ->
        val placeDescription = p.accessibleDescription.resolve()
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onFocus(p.id) }.padding(vertical = CiravaSpacing.sm).semantics { contentDescription = placeDescription },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(44.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Place, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(p.label.resolve(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(placeDescription, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private const val SLOW_AFTER_MILLIS = 8_000L
private const val PEEK_FRACTION = 0.42f
private const val FULL_FRACTION = 0.86f
private const val DRAG_THRESHOLD = 40f
private val SHEET_CORNER = 28.dp

/**
 * The map's people under the names this person gave them. Cirava has no global display
 * names — an account is an id — so a person's name is the reader's own label for them, and
 * someone unnamed is shown by a short form of their id rather than a made-up name.
 * Only the leading id is replaced; freshness, age and activity stay exactly as presented.
 */
internal fun MapScreenState.withNames(names: Map<AccountId, String>): MapScreenState {
    val named = this.copy(names = names)
    return named.copy(
        markers = markers.map { m ->
            val account = m.account ?: return@map m
            val name = named.nameOf(account)
            m.copy(
                label = m.label.withLead(account.value, name),
                accessibleDescription = m.accessibleDescription.withLead(account.value, name),
                pinDescription = m.pinDescription.withLead(account.value, name)
            )
        }
    )
}

internal fun MapScreenState.nameOf(account: AccountId): String =
    com.cirava.app.domain.identity.PersonNames.of(account, names[account])

/** The person's or place's name, the first part of a marker's label ("Sara" in "Sara · Live · 8s ago"). */
internal val MapMarker.name: UiText
    get() = (label as? UiText.Join)?.parts?.firstOrNull() ?: label

/** A label or description whose leading part is [old] verbatim, led by [new] instead; anything else is unchanged. */
private fun UiText.withLead(old: String, new: String): UiText =
    if (this is UiText.Join && parts.firstOrNull() == UiText.Raw(old)) copy(parts = listOf(new.raw()) + parts.drop(1)) else this

/**
 * A marker turned into a destination. A place keeps its identity; a person's marker keeps
 * the moment their position was captured, so the trip can say how old it is rather than
 * routing to a stale point as though it were current (docs/adr/0043).
 */
internal fun destinationOf(marker: MapMarker, name: String): com.cirava.app.domain.navigation.NavigationDestination {
    val account = marker.account
    return when {
        account != null -> com.cirava.app.domain.navigation.NavigationDestination.ofMember(
            member = account,
            coordinate = marker.coordinate,
            capturedAt = marker.capturedAt ?: java.time.Instant.now(),
            label = name
        )
        marker.placeId != null -> com.cirava.app.domain.navigation.NavigationDestination(
            label = name,
            coordinate = marker.coordinate,
            source = com.cirava.app.domain.navigation.DestinationSource.SavedPlace,
            placeId = marker.placeId!!.value
        )
        else -> com.cirava.app.domain.navigation.NavigationDestination.atPoint(marker.coordinate, name)
    }
}
