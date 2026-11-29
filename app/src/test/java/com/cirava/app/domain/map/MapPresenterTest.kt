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
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * What may be drawn, and — denial first — what may not: no own marker without a
 * position, no member marker without an Allowed decision, a fresh position or a
 * non-stale reading, no invented radius, and stale never indistinguishable from live.
 */
class MapPresenterTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z")
    private val here = Coordinate(48.85, 2.29)
    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")

    private fun presentation(
        coordinate: Coordinate? = here,
        freshness: LocationFreshness? = LocationFreshness.Live,
        radius: Float? = 20f,
        mode: LocationAccuracyMode? = LocationAccuracyMode.Precise,
        lastKnown: Boolean = false,
        age: String? = "8s ago"
    ) = LocationPresentationModel(
        headline = "x".raw(), detail = null, remediation = LocationRemediation.StopCollecting,
        coordinate = coordinate, accuracyRadiusMeters = radius, accuracyMode = mode, freshness = freshness,
        ageLabel = age?.raw(), capturedAt = now, source = LocationSource.Unknown, isLastKnown = lastKnown,
        isCollecting = true, caveats = emptyList()
    )

    private val noPosition = LocationPresentationModel(
        headline = "Cirava doesn't have location access".raw(), detail = null, remediation = LocationRemediation.RequestPermission,
        coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null, ageLabel = null,
        capturedAt = null, source = null, isLastKnown = false, isCollecting = false, caveats = emptyList()
    )

    private fun place(id: String = "p1", name: String = "Home") =
        Place(PlaceId(id), me, PlaceScope.Private, name, Coordinate(48.9, 2.4), null, PlaceSource.UserCreated, now, now)

    // ---- own location ----------------------------------------------------------------

    @Test
    fun `no coordinate means no own marker, whatever else is known`() {
        assertNull(MapPresenter.ownMarker(noPosition))
        assertTrue(MapPresenter.markers(noPosition, emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun `the own marker copies freshness, mode, radius and age — never invents them`() {
        val m = MapPresenter.ownMarker(presentation())!!
        assertEquals(MarkerKind.OwnLocation, m.kind)
        assertEquals(LocationFreshness.Live, m.freshness)
        assertEquals(20f, m.accuracyRadiusMeters)
        assertEquals(LocationAccuracyMode.Precise, m.accuracyMode)
        assertEquals("You · Live · 8s ago", m.label.en())
        assertEquals("Your location, updated 8s ago, live, precise, within about 20 metres.", m.accessibleDescription.en())

        val noRadius = MapPresenter.ownMarker(presentation(radius = null))!!
        assertNull(noRadius.accuracyRadiusMeters)
        assertFalse(noRadius.accessibleDescription.en().contains("within"))
    }

    @Test
    fun `a stale reading is never presented like a live one`() {
        val live = MapPresenter.ownMarker(presentation(freshness = LocationFreshness.Live))!!
        val stale = MapPresenter.ownMarker(presentation(freshness = LocationFreshness.Stale, age = "2h 5m ago"))!!
        assertNotEquals(live.label.en(), stale.label.en())
        assertTrue(stale.label.en().contains("Stale"))
        assertTrue(stale.accessibleDescription.en().contains("stale"))
        assertEquals(LocationFreshness.Stale, stale.freshness)
    }

    @Test
    fun `a last-known position keeps saying so`() {
        val m = MapPresenter.ownMarker(presentation(lastKnown = true))!!
        assertTrue(m.isLastKnown)
        assertTrue(m.label.en().startsWith("You · last known"))
        assertTrue(m.accessibleDescription.en().startsWith("Your last known location"))
    }

    @Test
    fun `approximate is named, not hidden`() {
        val m = MapPresenter.ownMarker(presentation(mode = LocationAccuracyMode.Approximate, radius = 2000f))!!
        assertEquals(LocationAccuracyMode.Approximate, m.accuracyMode)
        assertTrue(m.accessibleDescription.en().contains("approximate"))
    }

    // ---- places -----------------------------------------------------------------------

    @Test
    fun `a place marker states privacy and origin`() {
        val m = MapPresenter.placeMarker(place())
        assertEquals(MarkerKind.Place, m.kind)
        assertEquals(PlaceId("p1"), m.placeId)
        assertEquals("Home. Private place, added by you.", m.accessibleDescription.en())
        assertNull(m.freshness)
        assertNull(m.accuracyRadiusMeters)
    }

    // ---- members ----------------------------------------------------------------------

    @Test
    fun `a denied decision suppresses the member marker even with a fresh position`() {
        val denied = MemberLocation(sara, presentation(), Decision.Denied(DenialReason.NoLocationGrant))
        assertNull(MapPresenter.memberMarker(denied))
        assertTrue(MapPresenter.markers(noPosition, emptyList(), listOf(denied)).none { it.kind == MarkerKind.Member })
    }

    @Test
    fun `an allowed member without a position is not drawn, one with a stale reading is drawn faded with its age`() {
        val allowed = Decision.Allowed(Basis.LocationGrant)
        assertNull(MapPresenter.memberMarker(MemberLocation(sara, noPosition, allowed)))
        assertNull(MapPresenter.memberMarker(MemberLocation(sara, presentation(freshness = null), allowed)))
        // Offline or location off: still on the map at the last known position (2026-11-28), never as live.
        val stale = MapPresenter.memberMarker(MemberLocation(sara, presentation(freshness = LocationFreshness.Stale, age = "3 h ago"), allowed))!!
        assertEquals(LocationFreshness.Stale, stale.freshness)
        assertTrue(stale.label.en(), stale.label.en().contains("Stale"))
        assertTrue(stale.label.en(), stale.label.en().contains("3 h ago"))
        assertTrue(!stale.label.en().contains("Live"))
    }

    @Test
    fun `an allowed, recent member is drawn and says why`() {
        val m = MapPresenter.memberMarker(MemberLocation(sara, presentation(freshness = LocationFreshness.Recent, age = "3 min ago"), Decision.Allowed(Basis.LocationGrant)))!!
        assertEquals(MarkerKind.Member, m.kind)
        assertEquals(sara, m.account)
        assertEquals("acct_sara · Recent · 3 min ago", m.label.en())
        assertTrue(m.accessibleDescription.en().endsWith("shared with you by their choice."))
    }

    @Test
    fun `markers are assembled in order own, places, members`() {
        val list = MapPresenter.markers(
            presentation(),
            listOf(place("p1"), place("p2", "Work")),
            listOf(MemberLocation(sara, presentation(freshness = LocationFreshness.Recent), Decision.Allowed(Basis.LocationGrant)))
        )
        assertEquals(listOf(MarkerKind.OwnLocation, MarkerKind.Place, MarkerKind.Place, MarkerKind.Member), list.map { it.kind })
        assertEquals(list.size, list.map { it.id }.toSet().size)
    }

    // ---- viewport ---------------------------------------------------------------------

    @Test
    fun `the initial viewport is the person, else a place, else the world — never a made-up position`() {
        assertEquals(MapViewport(here, MapViewport.LOCATION_ZOOM), MapPresenter.initialViewport(presentation(), listOf(place())))
        assertEquals(MapViewport(place().coordinate, MapViewport.PLACE_ZOOM), MapPresenter.initialViewport(noPosition, listOf(place())))
        assertEquals(MapViewport.World, MapPresenter.initialViewport(noPosition, emptyList()))
    }

    @Test
    fun `a viewport cannot carry an impossible zoom`() {
        assertThrows(IllegalArgumentException::class.java) { MapViewport(here, 0f) }
        assertThrows(IllegalArgumentException::class.java) { MapViewport(here, 22f) }
    }

    // ---- people not drawn --------------------------------------------------------------

    @Test
    fun `hidden lists exactly the people markers leave out, each with its one reason`() {
        val tom = AccountId("acct_tom"); val ada = AccountId("acct_ada"); val ben = AccountId("acct_ben")
        val members = listOf(
            MemberLocation(sara, presentation(), Decision.Allowed(Basis.LocationGrant)),
            MemberLocation(tom, presentation(freshness = LocationFreshness.Stale, age = "3 h ago"), Decision.Allowed(Basis.LocationGrant)),
            MemberLocation(ada, presentation(), Decision.Denied(DenialReason.NoLocationGrant)),
            MemberLocation(ben, presentation(coordinate = null, freshness = null), Decision.Allowed(Basis.LocationGrant))
        )
        val unavailable = listOf(
            AccountId("acct_eve") to com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason.NeverPublished,
            AccountId("acct_kim") to com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason.SharingEnded,
            tom to com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason.NotAuthorized // stale reading outranks an older listing
        )
        val drawn = MapPresenter.markers(noPosition, emptyList(), members).map { it.account }
        val hidden = MapPresenter.hidden(members, unavailable)
        assertEquals("a stale reading is drawn too, at its last known position", listOf(sara, tom), drawn)
        assertEquals(
            listOf(
                HiddenPerson(ada, HiddenReason.NotSharedWithYou),
                HiddenPerson(ben, HiddenReason.NeverShared),
                HiddenPerson(AccountId("acct_eve"), HiddenReason.NeverShared),
                HiddenPerson(AccountId("acct_kim"), HiddenReason.SharingEnded)
            ),
            hidden
        )
        assertTrue(hidden.none { it.account in drawn })
        assertTrue(hidden.map { it.description.en() }.none { it.contains("48.") })
        // Tom's age now travels on his marker, where he is drawn.
        assertTrue(MapPresenter.markers(noPosition, emptyList(), members).single { it.account == tom }.label.en().contains("3 h ago"))
    }

    @Test
    fun `a transient circle-level problem is not a per-person reason`() {
        val h = MapPresenter.hidden(emptyList(), listOf(sara to com.cirava.app.domain.location.cloud.RemoteLocationUnavailableReason.Offline))
        assertEquals(HiddenReason.Unknown, h.single().reason)
    }

    // ---- the activity line (Phase 17 Checkpoint I, docs/adr/0046) --------------------------------

    private fun reading(
        kind: com.cirava.app.domain.activity.ActivityKind,
        certainty: com.cirava.app.domain.activity.ActivityCertainty = com.cirava.app.domain.activity.ActivityCertainty.High,
        at: Instant = now
    ) = com.cirava.app.domain.activity.ActivityReading(kind, certainty, at)

    private fun member(
        activity: com.cirava.app.domain.activity.ActivityReading? = null,
        freshness: LocationFreshness = LocationFreshness.Live,
        age: String? = "8s ago"
    ) = MemberLocation(sara, presentation(freshness = freshness, age = age), Decision.Allowed(Basis.LocationGrant), activity)

    @Test
    fun `a member's activity is appended to the label, after the freshness and the age`() {
        val marker = MapPresenter.memberMarker(member(reading(com.cirava.app.domain.activity.ActivityKind.Driving)), now)!!
        // The position is what the marker is for, so its freshness and age keep their place and the
        // activity goes last. "Driving" first would read as the headline fact about a person.
        assertEquals("acct_sara · Live · 8s ago · Driving", marker.label.en())
        assertEquals(com.cirava.app.domain.activity.ActivityKind.Driving, marker.activity?.kind)
    }

    @Test
    fun `no reading renders no activity at all, and never Stationary`() {
        val marker = MapPresenter.memberMarker(member(activity = null), now)!!
        assertEquals("acct_sara · Live · 8s ago", marker.label.en())
        assertNull(marker.activity)
        // The distinction the whole model protects: a tunnel, a flat battery and a closed app all
        // produce no reading, and "Stationary" for any of them is Cirava inventing a claim about
        // somebody's body out of missing data.
        assertFalse(marker.accessibleDescription.en(), marker.accessibleDescription.en().contains("stationary", ignoreCase = true))
    }

    @Test
    fun `an Unknown reading is the absence of a claim, so it renders as nothing`() {
        val unknown = reading(
            com.cirava.app.domain.activity.ActivityKind.Unknown,
            com.cirava.app.domain.activity.ActivityCertainty.Low
        )
        val marker = MapPresenter.memberMarker(member(unknown), now)!!
        assertEquals("acct_sara · Live · 8s ago", marker.label.en())
    }

    @Test
    fun `a reading older than two minutes says when rather than what`() {
        // An activity ages faster than a position. "Driving" beside a four-minute-old dot reads as
        // current, and is the one thing this must not do.
        val stale = reading(com.cirava.app.domain.activity.ActivityKind.Driving, at = now.minusSeconds(240))
        val marker = MapPresenter.memberMarker(member(stale), now)!!
        assertTrue(marker.label.en(), marker.label.en().contains("Driving"))
        assertTrue(marker.label.en(), marker.label.en().contains("ago"))
    }

    @Test
    fun `cycling carries its reason, because the hedge is permanent rather than temporary`() {
        val cycling = reading(
            com.cirava.app.domain.activity.ActivityKind.Cycling,
            com.cirava.app.domain.activity.ActivityCertainty.Medium
        )
        val marker = MapPresenter.memberMarker(member(cycling), now)!!
        assertTrue(marker.accessibleDescription.en(), marker.accessibleDescription.en().contains("brisk walk"))
    }

    @Test
    fun `the activity never replaces what a position has to carry`() {
        val marker = MapPresenter.memberMarker(member(reading(com.cirava.app.domain.activity.ActivityKind.Walking)), now)!!
        // Freshness, age, accuracy mode and the consent sentence all survive the new line.
        listOf("Live", "8s ago", "precise", "shared with you by their choice").forEach {
            assertTrue(marker.accessibleDescription.en(), marker.accessibleDescription.en().contains(it, ignoreCase = true))
        }
        assertEquals(LocationFreshness.Live, marker.freshness)
        assertEquals(20f, marker.accuracyRadiusMeters)
    }

    @Test
    fun `an activity does not rescue a member who may not be drawn at all`() {
        // Denial first: a reading is not a reason to show somebody. A stale position is drawn, but what they were
        // doing is said as when, never as now.
        val denied = MemberLocation(
            sara, presentation(), Decision.Denied(DenialReason.NoLocationGrant),
            reading(com.cirava.app.domain.activity.ActivityKind.Driving)
        )
        assertNull(MapPresenter.memberMarker(denied, now))
        val staleDriving = MapPresenter.memberMarker(member(reading(com.cirava.app.domain.activity.ActivityKind.Driving), freshness = LocationFreshness.Stale), now)!!
        assertEquals(LocationFreshness.Stale, staleDriving.freshness)
    }

    @Test
    fun `no coordinate reaches the label or the spoken description`() {
        val marker = MapPresenter.memberMarker(member(reading(com.cirava.app.domain.activity.ActivityKind.Driving)), now)!!
        listOf(marker.label.en(), marker.accessibleDescription.en()).forEach { text ->
            assertFalse(text, Regex("""-?\d{1,3}\.\d{3,}""").containsMatchIn(text))
        }
    }

    @Test
    fun `what TalkBack says of a pin never ages, because the library never updates it`() {
        val early = MapPresenter.ownMarker(presentation(age = "8s ago"))!!
        val later = MapPresenter.ownMarker(presentation(age = "8 min ago"))!!
        assertEquals(early.pinDescription.en(), later.pinDescription.en())
        assertEquals("Your location, live, precise.", early.pinDescription.en())
        assertTrue("the sheet still says it", later.accessibleDescription.en().contains("8 min ago"))
    }

    @Test
    fun `a person's battery reaches their marker, and only theirs`() {
        val allowed = Decision.Allowed(Basis.LocationGrant)
        val battery = BatteryReading(84, true, Instant.parse("2026-11-29T10:00:00Z"))
        val m = MapPresenter.memberMarker(MemberLocation(sara, presentation(), allowed, battery = battery))!!
        assertEquals(battery, m.battery)
        assertEquals(null, MapPresenter.memberMarker(MemberLocation(sara, presentation(), allowed))!!.battery)
        assertEquals("no battery for someone this viewer may not see", null, MapPresenter.memberMarker(MemberLocation(sara, presentation(), Decision.Denied(DenialReason.NoLocationGrant), battery = battery)))
    }
}
