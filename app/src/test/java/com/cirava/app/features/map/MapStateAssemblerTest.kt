package com.cirava.app.features.map

import com.cirava.app.testing.en
import com.cirava.app.core.text.raw
import com.cirava.app.data.location.cloud.CircleLocations
import com.cirava.app.data.location.cloud.UnavailableMember
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.cloud.RemoteLocation
import com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.map.CameraMode
import com.cirava.app.domain.map.CameraTarget
import com.cirava.app.domain.map.HiddenReason
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapViewport
import com.cirava.app.domain.map.MemberLocation
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.place.PlaceStoreStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The map's state rules without Android: scope filters to what the server listed for
 * that circle; hidden people are the complement of the drawn ones; a problem dates the
 * picture; the camera obeys the person, not the data.
 */
class MapStateAssemblerTest {

    private val now = Instant.parse("2026-09-20T12:00:00Z")
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val tom = AccountId("acct_tom")
    private val family = CircleId("c-family")
    private val trip = CircleId("c-trip")
    private val here = Coordinate(48.85, 2.29)
    private val there = Coordinate(48.86, 2.31)

    private fun presentation(coordinate: Coordinate? = here, freshness: LocationFreshness? = LocationFreshness.Live) = LocationPresentationModel(
        headline = "x".raw(), detail = null, remediation = LocationRemediation.StopCollecting,
        coordinate = coordinate, accuracyRadiusMeters = 10f, accuracyMode = LocationAccuracyMode.Precise, freshness = freshness,
        ageLabel = "8s ago".raw(), capturedAt = now, source = LocationSource.Unknown, isLastKnown = false, isCollecting = true, caveats = emptyList()
    )
    private val noPosition = presentation(coordinate = null, freshness = null).copy(remediation = LocationRemediation.RequestPermission)

    private fun remote(subject: AccountId, at: Coordinate) = RemoteLocation(subject, at, now, now, 10f, LocationPrecision.Precise, LocationSource.Unknown, false, null, null, 1)
    private fun circleData(id: CircleId, visible: List<RemoteLocation>, unavailable: List<UnavailableMember> = emptyList(), confirmedAt: Instant? = now, problem: RemoteLocationUnavailableReason? = null) =
        CircleLocations(id, visible.associateBy { it.subject }, unavailable, "v", null, confirmedAt, problem)

    private fun inputs(
        members: List<MemberLocation> = emptyList(),
        circles: List<Circle> = listOf(Circle(family, "Family", CircleKind.Permanent, me, now), Circle(trip, "Trip", CircleKind.Permanent, me, now)),
        data: Map<CircleId, CircleLocations> = emptyMap(),
        scope: MapScope = MapScope.Everyone,
        camera: CameraMode = CameraMode.Follow,
        own: LocationPresentationModel = presentation(),
        hasBackend: Boolean = true,
        selected: String? = null
    ) = MapStateAssembler.Inputs(
        subject = me, availability = MapAvailability.NotConfigured, storeStatus = PlaceStoreStatus.Ready, own = own,
        publication = LocationPublicationState.NotSharing, hasBackend = hasBackend, places = emptyList(), members = members,
        circles = circles, circleData = data, scope = scope, cameraMode = camera, mapLoaded = false, selectedMarkerId = selected, pickTarget = null
    )

    private val allowed = Decision.Allowed(Basis.LocationGrant)

    @Test
    fun `scoping to a circle keeps only the people the server listed for that circle`() {
        val members = listOf(MemberLocation(sara, presentation(there), allowed), MemberLocation(tom, presentation(there), allowed))
        val data = mapOf(
            family to circleData(family, visible = listOf(remote(sara, there))),
            trip to circleData(trip, visible = listOf(remote(tom, there)))
        )
        val everyone = MapStateAssembler.assemble(inputs(members, data = data))
        assertEquals(setOf(sara, tom), everyone.markers.mapNotNull { it.account }.toSet())

        val familyOnly = MapStateAssembler.assemble(inputs(members, data = data, scope = MapScope.Circle(family)))
        assertEquals(listOf(sara), familyOnly.markers.mapNotNull { it.account })
        assertTrue(familyOnly.hidden.none { it.account == tom })
        assertEquals(MapScope.Circle(family), familyOnly.scope)
    }

    @Test
    fun `a scope naming a circle the person left falls back to everyone`() {
        val s = MapStateAssembler.assemble(inputs(scope = MapScope.Circle(CircleId("gone"))))
        assertEquals(MapScope.Everyone, s.scope)
    }

    @Test
    fun `hidden people are the complement of the drawn ones, never the viewer`() {
        val members = listOf(
            MemberLocation(sara, presentation(there), allowed),
            MemberLocation(tom, presentation(there, LocationFreshness.Stale), allowed)
        )
        val data = mapOf(family to circleData(family, listOf(remote(sara, there), remote(tom, there)), unavailable = listOf(UnavailableMember(me, RemoteLocationUnavailableReason.NotAuthorized), UnavailableMember(AccountId("acct_eve"), RemoteLocationUnavailableReason.NeverPublished))))
        val s = MapStateAssembler.assemble(inputs(members, data = data))
        // A stale reading is drawn at its last known position (2026-11-28), so Tom is a marker, not a hidden person.
        assertEquals(listOf(sara, tom), s.markers.mapNotNull { it.account })
        assertEquals(LocationFreshness.Stale, s.markers.single { it.account == tom }.freshness)
        assertEquals(listOf(AccountId("acct_eve") to HiddenReason.NeverShared), s.hidden.map { it.account to it.reason })
        assertEquals(2, s.memberCount)
    }

    @Test
    fun `a problem dates the picture instead of erasing it`() {
        val members = listOf(MemberLocation(sara, presentation(there), allowed))
        val earlier = now.minusSeconds(300)
        val data = mapOf(family to circleData(family, listOf(remote(sara, there)), confirmedAt = earlier, problem = RemoteLocationUnavailableReason.Offline))
        val s = MapStateAssembler.assemble(inputs(members, data = data))
        assertEquals(listOf(sara), s.markers.mapNotNull { it.account })
        assertEquals(ConfirmationNote(earlier, RemoteLocationUnavailableReason.Offline), s.note)
        assertEquals("Showing what was last confirmed 5 min ago — you're offline", MapCopy.note(s.note!!, now).en())
    }

    @Test
    fun `nothing confirmed yet is said, and silence once everything is confirmed`() {
        val unconfirmed = MapStateAssembler.assemble(inputs(data = emptyMap()))
        assertEquals(ConfirmationNote(null, null), unconfirmed.note)
        assertEquals("Checking who's sharing with you…", MapCopy.note(unconfirmed.note!!, now).en())
        val confirmed = MapStateAssembler.assemble(inputs(data = mapOf(family to circleData(family, emptyList()), trip to circleData(trip, emptyList()))))
        assertNull(confirmed.note)
        // No backend, or no circles: nothing to check, nothing to say.
        assertNull(MapStateAssembler.assemble(inputs(hasBackend = false)).note)
        assertNull(MapStateAssembler.assemble(inputs(circles = emptyList())).note)
    }

    @Test
    fun `the camera obeys the person and a stale selection is dropped`() {
        val members = listOf(MemberLocation(sara, presentation(there), allowed))
        val manual = MapStateAssembler.assemble(inputs(members, camera = CameraMode.Manual(MapViewport(Coordinate(1.0, 1.0), 3f))))
        assertEquals(CameraTarget.Keep, manual.camera)
        assertTrue(!manual.followsUser)
        val focus = MapStateAssembler.assemble(inputs(members, camera = CameraMode.Focus("member:acct_sara"), selected = "member:acct_sara"))
        assertEquals(CameraTarget.Point(MapViewport(there, MapViewport.LOCATION_ZOOM)), focus.camera)
        assertEquals(sara, focus.selected?.account)
        val gone = MapStateAssembler.assemble(inputs(emptyList(), camera = CameraMode.Focus("member:acct_sara"), selected = "member:acct_sara"))
        assertNull(gone.selectedMarkerId)
        assertEquals(CameraTarget.Point(MapViewport(here, MapViewport.LOCATION_ZOOM)), gone.camera)
        val world = MapStateAssembler.assemble(inputs(own = noPosition))
        assertEquals(CameraTarget.Point(MapViewport.World), world.camera)
    }
}
