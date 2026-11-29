package com.cirava.app.features.map

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.offset
import kotlinx.coroutines.launch
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.map.CameraTarget
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.ui.theme.LocalCiravaExtendedColors
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.Dash
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.maps.android.compose.CameraMoveStartedReason
import com.google.maps.android.compose.Circle
import com.google.maps.android.compose.ComposeMapColorScheme
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.MarkerComposable
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState
import kotlin.math.abs

/**
 * The only file in the app that imports Google Maps types (docs/adr/0013, 0042). It
 * renders Cirava's [MapMarker]s and takes the camera where a [CameraTarget] says; it
 * decides nothing. The blue "my location" layer is off: Cirava draws its own marker
 * from the truth model, so the map can never show a position the engine did not report.
 *
 * Markers are Cirava's own, drawn in Compose ([MarkerComposable]): a dot for this
 * device, a lettered disc for a person, a lettered tile for a place — no vendor pins.
 * Freshness and accuracy are encoded without relying on colour: the marker title and
 * content description carry the words, last-known markers are translucent, and an
 * approximate radius is a dashed ring where a precise one is solid.
 *
 * Camera: a [CameraTarget.Point] animates to a viewport, a [CameraTarget.Bounds] frames
 * coordinates with padding (only once the map has laid out, or the SDK throws), and
 * [CameraTarget.Keep] does nothing. A gesture is reported back once, at its end, and
 * nothing here moves the camera after that until the target changes.
 */
@Composable
fun CiravaGoogleMap(
    markers: List<MapMarker>,
    camera: CameraTarget,
    /** The route to draw, already decoded. Empty when there is no trip or preview. */
    routeShape: List<Coordinate>,
    onUserMovedCamera: (MapViewport) -> Unit,
    onSelect: (String) -> Unit,
    onLongPress: (Coordinate) -> Unit,
    onLoaded: () -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    /** A group zooming cannot part (people at one spot): the screen offers them by name. */
    onChooseFromGroup: (List<String>) -> Unit = { ids -> ids.firstOrNull()?.let(onSelect) }
) {
    val colors = LocalCiravaExtendedColors.current
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val initial = (camera as? CameraTarget.Point)?.viewport ?: MapViewport.World
    val cameraPositionState = rememberCameraPositionState {
        position = CameraPosition.fromLatLngZoom(initial.center.toLatLng(), initial.zoom)
    }
    var laidOut by remember { mutableStateOf(false) }
    val reducedMotion = com.cirava.app.core.design.rememberReducedMotionEnabled()

    // Take the camera to the target when it changes; a gesture that was just reported
    // back yields Keep, so it is never re-animated. Bounds wait for the first layout.
    LaunchedEffect(camera, laidOut) {
        if (cameraPositionState.isMoving) return@LaunchedEffect
        when (camera) {
            CameraTarget.Keep -> Unit
            is CameraTarget.Point -> {
                val current = cameraPositionState.position
                val v = camera.viewport
                val same = abs(current.target.latitude - v.center.latitude) < EPSILON &&
                    abs(current.target.longitude - v.center.longitude) < EPSILON &&
                    abs(current.zoom - v.zoom) < ZOOM_EPSILON
                if (!same) {
                    val update = CameraUpdateFactory.newLatLngZoom(v.center.toLatLng(), v.zoom)
                    if (reducedMotion) cameraPositionState.move(update) else cameraPositionState.animate(update)
                }
            }
            is CameraTarget.Bounds -> if (laidOut) {
                val bounds = LatLngBounds.builder().apply { camera.coordinates.forEach { include(it.toLatLng()) } }.build()
                val padding = with(density) { BOUNDS_PADDING_DP.dp.roundToPx() }
                runCatching {
                    val update = CameraUpdateFactory.newLatLngBounds(bounds, padding)
                    if (reducedMotion) cameraPositionState.move(update) else cameraPositionState.animate(update)
                }
            }
        }
    }

    // Report the end of a user gesture, once, as the new manual viewport.
    var wasGesture by remember { mutableStateOf(false) }
    LaunchedEffect(cameraPositionState.isMoving) {
        if (cameraPositionState.isMoving) {
            wasGesture = cameraPositionState.cameraMoveStartedReason == CameraMoveStartedReason.GESTURE
        } else if (wasGesture) {
            wasGesture = false
            val p = cameraPositionState.position
            runCatching { MapViewport(Coordinate(p.target.latitude, p.target.longitude), p.zoom.coerceIn(MapViewport.MIN_ZOOM, MapViewport.MAX_ZOOM)) }
                .getOrNull()?.let(onUserMovedCamera)
        }
    }

    // People closer together than their markers at this zoom are drawn as one group (2026-11-28); half-zoom steps so
    // a pinch does not regroup on every frame.
    val zoomStep by remember { androidx.compose.runtime.derivedStateOf { kotlin.math.floor(cameraPositionState.position.zoom * 2f) / 2f } }
    val people = markers.filter { it.kind == MarkerKind.Member }
    val groups = remember(people, zoomStep) { clusterPeople(people, zoomStep).filter { it.isGroup } }
    val grouped = remember(groups) { groups.flatMap { g -> g.members.map { it.id } }.toSet() }
    val groupScope = androidx.compose.runtime.rememberCoroutineScope()

    val mapDescription = stringResource(R.string.map_description)
    GoogleMap(
        modifier = modifier.semantics { contentDescription = mapDescription },
        cameraPositionState = cameraPositionState,
        properties = MapProperties(isMyLocationEnabled = false),
        uiSettings = MapUiSettings(
            myLocationButtonEnabled = false,
            zoomControlsEnabled = false,
            mapToolbarEnabled = false,
            tiltGesturesEnabled = false,
            compassEnabled = true
        ),
        mapColorScheme = ComposeMapColorScheme.FOLLOW_SYSTEM,
        contentPadding = contentPadding,
        onMapLoaded = { laidOut = true; onLoaded() },
        onMapLongClick = { latLng -> runCatching { Coordinate(latLng.latitude, latLng.longitude) }.getOrNull()?.let(onLongPress) }
    ) {
        // The route goes down first so a person or a place is never hidden behind the line
        // (phase brief: a polyline must not obscure circle members).
        if (routeShape.size >= 2) {
            val line = routeShape.map { it.toLatLng() }
            Polyline(points = line, color = scheme.primary.copy(alpha = 0.35f), width = 26f, zIndex = 0f)
            Polyline(points = line, color = scheme.primary, width = 12f, zIndex = 0f)
        }
        val photoVersions = com.cirava.app.data.people.PersonPhotos.photos.collectAsState().value.mapValues { it.value.version }
        groups.forEach { g ->
            val names = g.members.map { it.name.resolve() }
            val groupDescription = androidx.compose.ui.res.pluralStringResource(R.plurals.map_group_description, g.members.size, g.members.size, names.joinToString())
            key("group:" + g.members.joinToString { it.id }) {
                MarkerComposable(
                    "group", names, g.members.map { it.account?.value }, g.members.map { it.freshness }, g.members.map { photoVersions[it.account?.value] },
                    state = rememberUpdatedMarkerState(g.center.toLatLng()),
                    title = names.joinToString(),
                    contentDescription = groupDescription,
                    anchor = Offset(0.5f, 0.5f),
                    zIndex = 1.5f,
                    onClick = {
                        val zoom = cameraPositionState.position.zoom
                        // Closer, so they separate into their own markers; when even the closest zoom would not part them
                        // (the same house), offer them by name instead of zooming for ever.
                        if (separatesByZooming(g, zoom)) groupScope.launch { cameraPositionState.animate(CameraUpdateFactory.newLatLngZoom(g.center.toLatLng(), zoomToSeparate(zoom))) }
                        else onChooseFromGroup(g.members.map { it.id })
                        true
                    }
                ) {
                    GroupMarkerContent(g, scheme.surface)
                }
            }
        }
        markers.filter { it.id !in grouped }.forEach { marker ->
            val pinDescription = marker.pinDescription.resolve()
            // Also keyed on what TalkBack says, because the library never updates it on a pin already drawn.
            key(marker.id, pinDescription) {
                val position = marker.coordinate.toLatLng()
                val translucent = marker.isLastKnown || marker.freshness == LocationFreshness.Stale
                val fill = when (marker.kind) {
                    MarkerKind.OwnLocation -> scheme.primary
                    MarkerKind.Member -> scheme.tertiary
                    MarkerKind.Place -> scheme.secondaryContainer
                }
                val ink = when (marker.kind) {
                    MarkerKind.OwnLocation -> scheme.onPrimary
                    MarkerKind.Member -> scheme.onTertiary
                    MarkerKind.Place -> scheme.onSecondaryContainer
                }
                // Keyed on what the bitmap shows — kind, glyph, colours — not the label, whose age changes every tick.
                val markerLabel = marker.label.resolve()
                val glyph = if (marker.kind == MarkerKind.Place) MarkerGlyphs.placeGlyph(marker.placeKind) else MarkerGlyphs.initial(markerLabel)
                MarkerComposable(
                    marker.kind, glyph, fill, ink, marker.account?.value ?: "", marker.freshness ?: "none", photoVersions[marker.account?.value] ?: 0L,
                    state = rememberUpdatedMarkerState(position),
                    title = markerLabel,
                    contentDescription = pinDescription,
                    alpha = if (translucent) 0.55f else 1f,
                    anchor = Offset(0.5f, 0.5f),
                    // People above your own dot: someone at the same place as you was hidden under it and could not be
                    // tapped (two phones, 2026-11-29). Your own position is in the sheet.
                    zIndex = if (marker.kind == MarkerKind.Member) 2f else 1f,
                    onClick = { onSelect(marker.id); true }
                ) {
                    CiravaMarkerContent(marker, fill, ink, scheme.surface)
                }
                val radius = marker.accuracyRadiusMeters
                if (radius != null) {
                    val approximate = marker.accuracyMode == LocationAccuracyMode.Approximate
                    val tint = if (approximate) colors.info else colors.success
                    Circle(
                        center = position,
                        radius = radius.toDouble(),
                        strokeColor = tint.copy(alpha = if (translucent) 0.4f else 0.8f),
                        fillColor = tint.copy(alpha = if (translucent) 0.05f else 0.12f),
                        strokeWidth = 3f,
                        strokePattern = if (approximate) listOf(Dash(24f), Gap(14f)) else null
                    )
                }
            }
        }
    }
}

/** Cirava's marker glyphs. Rendered to a bitmap once per (kind, label, colours) by the adapter. */
@Composable
private fun CiravaMarkerContent(marker: MapMarker, fill: Color, ink: Color, ring: Color) {
    when (marker.kind) {
        MarkerKind.OwnLocation -> Box(
            modifier = Modifier.size(22.dp).background(ring, CircleShape).padding(3.dp).background(fill, CircleShape)
        )
        // The person's own avatar, in the same tone and freshness ring as their row in the sheet (2026-11-28).
        MarkerKind.Member -> Box(
            modifier = Modifier.size(48.dp).background(ring, CircleShape).padding(2.dp),
            contentAlignment = Alignment.Center
        ) {
            com.cirava.app.core.design.component.PersonAvatar(name = marker.name.resolve(), key = marker.account?.value ?: marker.id, size = 44.dp, freshness = marker.freshness)
        }
        MarkerKind.Place -> Box(
            modifier = Modifier.size(30.dp).border(2.dp, ring, RoundedCornerShape(8.dp)).background(fill, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(MarkerGlyphs.placeGlyph(marker.placeKind), color = ink, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** A group: up to three overlapping avatars and how many people it holds. */
@Composable
private fun GroupMarkerContent(group: PeopleCluster, ring: Color) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier.background(ring, RoundedCornerShape(28.dp)).padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        group.members.take(3).forEachIndexed { i, m ->
            com.cirava.app.core.design.component.PersonAvatar(
                name = m.name.resolve(), key = m.account?.value ?: m.id, size = 38.dp, freshness = m.freshness,
                modifier = Modifier.padding(start = if (i == 0) 0.dp else 0.dp).then(if (i > 0) Modifier.offset(x = (-10 * i).dp) else Modifier)
            )
        }
        if (group.members.size > 3) Text("+" + (group.members.size - 3), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 6.dp))
    }
}

/** The one or two characters a marker shows. Pure, so the choice is tested without a canvas. */
object MarkerGlyphs {
    /** First letter of the label's first word, upper-cased; account ids like `acct_sara` drop their prefix. */
    fun initial(label: String): String {
        val word = label.substringBefore(" ·").substringBefore(' ').removePrefix("acct_").trim()
        return word.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
    }

    /** A place shows its kind's letter; a custom place, a dot. */
    fun placeGlyph(kind: PlaceKind?): String = when (kind) {
        PlaceKind.Home -> "H"
        PlaceKind.School -> "S"
        PlaceKind.Work -> "W"
        PlaceKind.Custom, null -> "•"
    }
}

private fun Coordinate.toLatLng(): LatLng = LatLng(latitude, longitude)

private const val EPSILON = 1e-6
private const val ZOOM_EPSILON = 0.01f
private const val BOUNDS_PADDING_DP = 72
