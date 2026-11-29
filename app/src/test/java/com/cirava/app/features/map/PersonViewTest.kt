package com.cirava.app.features.map

import com.cirava.app.core.text.raw
import com.cirava.app.data.location.cloud.RealtimeState
import com.cirava.app.data.location.cloud.SharingDecision
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.cloud.LocationPublicationState
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import com.cirava.app.domain.map.HiddenPerson
import com.cirava.app.domain.map.HiddenReason
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.features.location.CloudSharingUi
import com.cirava.app.features.location.GivenShare
import com.cirava.app.features.location.Shareable
import com.cirava.app.features.location.setupCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The person screen, the map's invitation and the set-up's choices (2026-11-28), as pure functions over state:
 * a position only when the map holds one for this viewer, the place someone is at only within 150 m of a place the
 * viewer can see, an invitation only to someone who shares with nobody and has somebody to share with.
 */
class PersonViewTest {
    private val sara = AccountId("acct_sara")
    private val tom = AccountId("acct_tom")
    private val home = Coordinate(33.70, 73.05)
    private val test = CircleId("c-test")

    private fun member(account: AccountId, at: Coordinate, freshness: LocationFreshness = LocationFreshness.Live) = MapMarker(
        id = "member:${account.value}", kind = MarkerKind.Member, coordinate = at, label = account.value.raw(), freshness = freshness,
        accuracyRadiusMeters = 20f, accuracyMode = null, isLastKnown = false, accessibleDescription = account.value.raw(), account = account
    )
    private fun place(name: String, at: Coordinate) = MapMarker(
        id = "place:$name", kind = MarkerKind.Place, coordinate = at, label = name.raw(), freshness = null,
        accuracyRadiusMeters = null, accuracyMode = null, isLastKnown = false, accessibleDescription = name.raw()
    )
    private fun north(c: Coordinate, m: Double) = Coordinate(c.latitude + m / 111_320.0, c.longitude)

    @Test
    fun `a person is at the nearest visible place within 150 metres, and at none beyond`() {
        val atSixty = member(sara, north(home, 60.0))
        // Home is 60 m away, School 140 m: both within 150 m, the nearer one is where she is.
        assertEquals("place:Home", placeAt(atSixty, listOf(atSixty, place("School", north(home, 200.0)), place("Home", home)))?.id)
        assertEquals("place:School", placeAt(member(sara, north(home, 300.0)), listOf(place("Home", home), place("School", north(home, 200.0))))?.id)
        assertNull("400 m from the only place: at no place", placeAt(member(sara, north(home, 400.0)), listOf(place("Home", home))))
        assertNull("other people are not places", placeAt(atSixty, listOf(member(tom, north(home, 60.0)))))
        // An approximate position is blurred on purpose: no place is claimed from it (two phones, 2026-11-29).
        val blurred = member(sara, home).copy(accuracyMode = com.cirava.app.domain.location.LocationAccuracyMode.Approximate)
        assertNull(placeAt(blurred, listOf(place("Home", home))))
    }

    @Test
    fun `the person view has a position only when the map holds one for this viewer`() {
        fun state(markers: List<MapMarker>, hidden: List<HiddenPerson>) = MapScreenState(
            availability = com.cirava.app.domain.map.MapAvailability.Available, storeStatus = com.cirava.app.domain.place.PlaceStoreStatus.Ready,
            own = com.cirava.app.domain.location.LocationPresentationModel(
                headline = "x".raw(), detail = null, remediation = com.cirava.app.domain.location.LocationRemediation.StopCollecting,
                coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null, ageLabel = null, capturedAt = null,
                source = com.cirava.app.domain.location.LocationSource.Unknown, isLastKnown = false, isCollecting = false, caveats = emptyList()
            ), publication = LocationPublicationState.NotSharing,
            hasBackend = true, circles = emptyList(), scope = MapScope.Everyone, markers = markers, hidden = hidden,
            note = null, cameraMode = com.cirava.app.domain.map.CameraMode.FitAll, camera = com.cirava.app.domain.map.CameraTarget.Point(com.cirava.app.domain.map.MapViewport.World),
            mapLoaded = true, selectedMarkerId = null, pickTarget = null
        )
        val seen = personView(state(listOf(member(sara, home), place("Home", home)), emptyList()), sara)
        assertNotNull(seen.marker); assertEquals("place:Home", seen.place?.id); assertNull(seen.hiddenReason)

        val stale = personView(state(listOf(member(sara, home, LocationFreshness.Stale)), emptyList()), sara)
        assertEquals("offline: still there, at the last known position", LocationFreshness.Stale, stale.marker?.freshness)

        val notShared = personView(state(listOf(member(tom, home)), listOf(HiddenPerson(sara, HiddenReason.NotSharedWithYou))), sara)
        assertNull("no position for someone who does not share with this viewer", notShared.marker)
        assertNull(notShared.place)
        assertNotNull(notShared.hiddenReason)
    }

    private fun ui(decision: SharingDecision, given: Int, shareable: List<Shareable>) = CloudSharingUi(
        available = true, decision = decision, enabled = decision == SharingDecision.Enabled, continuous = true, precision = LocationPrecision.Precise,
        publication = LocationPublicationState.Preparing,
        given = (1..given).map { GivenShare(LocationShareGrant(GrantId("g$it"), AccountId("me"), AccountId("r$it"), test, LocationShareScope.Continuous, Instant.EPOCH, null, GrantState.Granted), "Test") },
        receivedFrom = emptyList(), shareable = shareable, realtime = RealtimeState.Disconnected, realtimeMode = "poll", serverTime = null, busy = false, problem = null
    )

    @Test
    fun `the map invites only someone who shares with nobody and has somebody to share with`() {
        val someone = listOf(Shareable(test, "Test", sara))
        assertTrue(shouldInviteToShare(ui(SharingDecision.NotConfigured, 0, someone)))
        assertTrue("paused: invited back, never switched on", shouldInviteToShare(ui(SharingDecision.Paused, 1, someone)))
        assertTrue(shouldInviteToShare(ui(SharingDecision.Enabled, 0, someone)))
        assertFalse("already sharing with someone", shouldInviteToShare(ui(SharingDecision.Enabled, 1, someone)))
        assertFalse("nobody to share with", shouldInviteToShare(ui(SharingDecision.NotConfigured, 0, emptyList())))
    }

    @Test
    fun `the set-up offers the people of the circle just joined, or of every circle`() {
        val family = CircleId("c-family")
        val ui = ui(SharingDecision.NotConfigured, 0, listOf(Shareable(test, "Test", sara), Shareable(family, "Family", tom)))
        assertEquals(listOf(sara), setupCandidates(ui, test.value).map { it.account })
        assertEquals(listOf(sara, tom), setupCandidates(ui, null).map { it.account })
    }

    @Test
    fun `how long they see you - the longest grant, and until you stop wins`() {
        val one = java.time.Instant.parse("2026-11-29T04:00:00Z"); val eight = java.time.Instant.parse("2026-11-29T11:00:00Z")
        org.junit.Assert.assertEquals(one, sharingUntil(listOf(one)))
        org.junit.Assert.assertEquals(eight, sharingUntil(listOf(one, eight)))
        org.junit.Assert.assertNull(sharingUntil(listOf(one, null)))
        org.junit.Assert.assertNull(sharingUntil(listOf(null)))
    }
}
