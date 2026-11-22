package com.cirava.app.domain.map

import com.cirava.app.testing.en
import com.cirava.app.core.text.raw
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The camera rule as facts: a person exploring the map is never overridden; framing
 * only frames people; nothing is ever pointed at a fabricated position.
 */
class MapCameraPolicyTest {

    private val now = Instant.parse("2026-09-20T12:00:00Z")
    private val here = Coordinate(48.8500, 2.2900)
    private val nearby = Coordinate(48.8503, 2.2900) // ~33 m north
    private val across = Coordinate(48.8600, 2.3100) // ~1.8 km away
    private val me = AccountId("acct_me")

    private fun own(coordinate: Coordinate?) = LocationPresentationModel(
        headline = "x".raw(), detail = null, remediation = LocationRemediation.StopCollecting,
        coordinate = coordinate, accuracyRadiusMeters = 10f, accuracyMode = LocationAccuracyMode.Precise,
        freshness = coordinate?.let { LocationFreshness.Live }, ageLabel = null, capturedAt = now,
        source = LocationSource.Unknown, isLastKnown = false, isCollecting = true, caveats = emptyList()
    )

    private fun marker(id: String, kind: MarkerKind, at: Coordinate) = MapMarker(
        id = id, kind = kind, coordinate = at, label = id.raw(), freshness = LocationFreshness.Live,
        accuracyRadiusMeters = null, accuracyMode = null, isLastKnown = false, accessibleDescription = id.raw()
    )

    private val place = Place(PlaceId("p"), me, PlaceScope.Private, "Home", Coordinate(48.9, 2.4), null, PlaceSource.UserCreated, now, now)
    private val none = own(null)

    @Test
    fun `manual is never overridden, whatever arrives`() {
        val manual = CameraMode.Manual(MapViewport(Coordinate(10.0, 10.0), 5f))
        assertEquals(CameraTarget.Keep, MapCameraPolicy.target(manual, own(here), listOf(marker("m", MarkerKind.Member, across)), listOf(place)))
        assertEquals(CameraTarget.Keep, MapCameraPolicy.target(manual, none, emptyList(), emptyList()))
    }

    @Test
    fun `follow looks at this device, else the members, else the first place, else the world`() {
        assertEquals(CameraTarget.Point(MapViewport(here, MapViewport.LOCATION_ZOOM)), MapCameraPolicy.target(CameraMode.Follow, own(here), emptyList(), listOf(place)))
        val members = listOf(marker("a", MarkerKind.Member, here), marker("b", MarkerKind.Member, across))
        assertEquals(CameraTarget.Bounds(listOf(here, across)), MapCameraPolicy.target(CameraMode.Follow, none, members, listOf(place)))
        assertEquals(CameraTarget.Point(MapViewport(place.coordinate, MapViewport.PLACE_ZOOM)), MapCameraPolicy.target(CameraMode.Follow, none, listOf(marker("p", MarkerKind.Place, place.coordinate)), listOf(place)))
        assertEquals(CameraTarget.Point(MapViewport.World), MapCameraPolicy.target(CameraMode.Follow, none, emptyList(), emptyList()))
    }

    @Test
    fun `fit frames people not places and a lone person or a tight cluster is a point`() {
        val ownMarker = marker(MapPresenter.OWN_MARKER_ID, MarkerKind.OwnLocation, here)
        val far = marker("far", MarkerKind.Place, across)
        assertEquals(CameraTarget.Point(MapViewport(here, MapViewport.LOCATION_ZOOM)), MapCameraPolicy.target(CameraMode.FitAll, own(here), listOf(ownMarker, far), emptyList()))
        val close = listOf(ownMarker, marker("m", MarkerKind.Member, nearby))
        assertEquals(CameraTarget.Point(MapViewport(here, MapViewport.LOCATION_ZOOM)), MapCameraPolicy.target(CameraMode.FitAll, own(here), close, emptyList()))
        val spread = listOf(ownMarker, marker("m", MarkerKind.Member, across), far)
        assertEquals(CameraTarget.Bounds(listOf(here, across)), MapCameraPolicy.target(CameraMode.FitAll, own(here), spread, emptyList()))
        // Nobody to frame: the same answer as Follow, never an invented centre.
        assertEquals(CameraTarget.Point(MapViewport.World), MapCameraPolicy.target(CameraMode.FitAll, none, listOf(far), emptyList()))
    }

    @Test
    fun `focus looks at the marker and falls back to follow once it is gone`() {
        val member = marker("member:sara", MarkerKind.Member, across)
        assertEquals(CameraTarget.Point(MapViewport(across, MapViewport.LOCATION_ZOOM)), MapCameraPolicy.target(CameraMode.Focus("member:sara"), own(here), listOf(member), emptyList()))
        assertEquals(CameraTarget.Point(MapViewport(here, MapViewport.LOCATION_ZOOM)), MapCameraPolicy.target(CameraMode.Focus("member:sara"), own(here), emptyList(), emptyList()))
    }

    @Test
    fun `span is the widest pairwise distance`() {
        assertEquals(0.0, MapCameraPolicy.span(listOf(here)), 0.0)
        val s = MapCameraPolicy.span(listOf(here, nearby, across))
        assertTrue(s > 1_500 && s < 2_500)
        assertTrue(MapCameraPolicy.span(listOf(here, nearby)) < MapCameraPolicy.TIGHT_SPAN_METERS)
    }
}
