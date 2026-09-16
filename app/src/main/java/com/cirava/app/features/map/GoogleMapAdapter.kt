package com.cirava.app.features.map

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.ui.theme.LocalCiravaExtendedColors
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.Dash
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.CameraMoveStartedReason
import com.google.maps.android.compose.Circle
import com.google.maps.android.compose.ComposeMapColorScheme
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState
import kotlin.math.abs

/**
 * The only file in the app that imports Google Maps types (docs/adr/0013). It renders
 * Cirava's [MapMarker]s and follows a [MapViewport]; it decides nothing. The blue
 * "my location" layer is off: Cirava draws its own marker from the truth model, so the
 * map can never show a position the engine did not report.
 *
 * Freshness and accuracy are encoded without relying on colour: the marker title
 * carries the words, stale and last-known markers are drawn translucent, and an
 * approximate radius is a dashed ring where a precise one is solid.
 */
@Composable
fun CiravaGoogleMap(
    markers: List<MapMarker>,
    viewport: MapViewport,
    followsUser: Boolean,
    onUserMovedCamera: (MapViewport) -> Unit,
    onSelect: (String) -> Unit,
    onLongPress: (Coordinate) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalCiravaExtendedColors.current
    val cameraPositionState = rememberCameraPositionState {
        position = CameraPosition.fromLatLngZoom(viewport.center.toLatLng(), viewport.zoom)
    }

    // Follow the ViewModel's viewport only while it differs from where the camera is;
    // a gesture that was just reported back must not be re-animated.
    LaunchedEffect(viewport, followsUser) {
        val current = cameraPositionState.position
        val same = abs(current.target.latitude - viewport.center.latitude) < EPSILON &&
            abs(current.target.longitude - viewport.center.longitude) < EPSILON &&
            abs(current.zoom - viewport.zoom) < ZOOM_EPSILON
        if (!same && !cameraPositionState.isMoving) {
            cameraPositionState.animate(CameraUpdateFactory.newLatLngZoom(viewport.center.toLatLng(), viewport.zoom))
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

    GoogleMap(
        modifier = modifier.semantics { contentDescription = "Map" },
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
        onMapLongClick = { latLng -> runCatching { Coordinate(latLng.latitude, latLng.longitude) }.getOrNull()?.let(onLongPress) }
    ) {
        markers.forEach { marker ->
            key(marker.id) {
                val position = marker.coordinate.toLatLng()
                val translucent = marker.isLastKnown || marker.freshness == LocationFreshness.Stale
                Marker(
                    state = rememberUpdatedMarkerState(position),
                    title = marker.label,
                    alpha = if (translucent) 0.5f else 1f,
                    icon = BitmapDescriptorFactory.defaultMarker(
                        when (marker.kind) {
                            MarkerKind.OwnLocation -> BitmapDescriptorFactory.HUE_AZURE
                            MarkerKind.Place -> BitmapDescriptorFactory.HUE_VIOLET
                            MarkerKind.Member -> BitmapDescriptorFactory.HUE_GREEN
                        }
                    ),
                    onClick = { onSelect(marker.id); true }
                )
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

private fun Coordinate.toLatLng(): LatLng = LatLng(latitude, longitude)

private const val EPSILON = 1e-6
private const val ZOOM_EPSILON = 0.01f

