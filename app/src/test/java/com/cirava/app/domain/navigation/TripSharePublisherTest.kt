package com.cirava.app.domain.navigation

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The sharing promises, checked rather than trusted (docs/adr/0043).
 *
 * The one that matters most is the failure case: a person who is told their circle can
 * follow them, when the share never happened, has been misled about the only thing they
 * asked for. Every refusal here is therefore expected to roll the choice back and say so.
 */
class TripSharePublisherTest {

    private val now = Instant.parse("2026-09-25T09:00:00Z")
    private val family = CircleId("circle_family")
    private val work = CircleId("circle_work")
    private val destination = NavigationDestination.atPoint(Coordinate(31.5500, 74.3500), "The clinic")

    private val route = RoutePlan(
        id = RouteId("r1"), origin = Coordinate(31.5200, 74.3500), destination = destination,
        mode = TravelMode.Drive, distanceMeters = 3300, duration = Duration.ofMinutes(20),
        polyline = Polyline.encode(listOf(Coordinate(31.5200, 74.3500), Coordinate(31.5500, 74.3500))),
        computedAt = now
    )

    private fun trip(state: TripState = TripState.Active) = Trip(
        id = TripId("trip_1"), subject = AccountId("acct_me"), destination = destination, route = route,
        state = state, plannedAt = now, startedAt = if (state == TripState.Planned) null else now,
        endedAt = if (state.isTerminal) now.plusSeconds(600) else null
    )

    private val eta = Eta.fromPlan(route, now)

    /** A gateway that records what it was asked and can be told to refuse. */
    private class Recording : TripSharingGateway {
        val starts = mutableListOf<Pair<TripId, List<CircleId>>>()
        val revokes = mutableListOf<Pair<TripId, CircleId>>()
        var reports = 0
        var refuseStart = false
        var refuseRevoke = false
        var refuseReport = false

        override suspend fun start(trip: Trip, shareWith: List<CircleId>, shareUntil: Instant?): TripShareOutcome<Unit> {
            starts += trip.id to shareWith
            return if (refuseStart) TripShareOutcome.Err(TripShareError.Unavailable) else TripShareOutcome.Ok(Unit)
        }

        override suspend fun report(trip: Trip, eta: EtaSnapshot?, progress: TripProgress?): TripShareOutcome<Unit> {
            reports++
            return if (refuseReport) TripShareOutcome.Err(TripShareError.NoNetwork) else TripShareOutcome.Ok(Unit)
        }

        override suspend fun revoke(tripId: TripId, circleId: CircleId): TripShareOutcome<Unit> {
            revokes += tripId to circleId
            return if (refuseRevoke) TripShareOutcome.Err(TripShareError.NoNetwork) else TripShareOutcome.Ok(Unit)
        }

        override suspend fun tripsIn(circleId: CircleId): TripShareOutcome<List<SharedTrip>> = TripShareOutcome.Ok(emptyList())
    }

    @Test
    fun `a trip nobody was chosen for sends nothing at all`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)

        assertNull(publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null))
        assertNull(publisher.onEvent(TripEvent.EtaUpdated, trip(), eta, null))
        assertNull(publisher.onEvent(TripEvent.Completed, trip(TripState.Completed), eta, null))

        assertTrue("no chosen circle means no call, not an empty call", gateway.starts.isEmpty())
        assertEquals(0, gateway.reports)
        assertFalse(publisher.isSharing)
    }

    @Test
    fun `starting shares with exactly the chosen circles, and progress goes only to them`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)

        assertNull(publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null))
        assertEquals(listOf(TripId("trip_1") to listOf(family)), gateway.starts)
        assertEquals(setOf(family), publisher.sharedWith)
        assertTrue(publisher.isSharing)

        assertNull(publisher.onEvent(TripEvent.EtaUpdated, trip(), eta, null))
        assertEquals(1, gateway.reports)
        assertEquals("a report must not open a second share", 1, gateway.starts.size)
    }

    @Test
    fun `choosing before departure shares nothing until the trip starts`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)

        // Chosen while the trip is still only planned: a choice, not a disclosure.
        publisher.toggle(family, liveTrip = trip(TripState.Planned))
        assertEquals(setOf(family), publisher.audience)
        assertTrue(gateway.starts.isEmpty())
        assertFalse(publisher.isSharing)
    }

    @Test
    fun `a refused share is rolled back rather than reported as sharing`() = runTest {
        val gateway = Recording().apply { refuseStart = true }
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)

        val complaint = publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)
        assertEquals(TripSharePublisher.Complaint.ShareFailed, complaint)
        assertFalse("a failed share must not look like sharing", publisher.isSharing)
        assertTrue("and must not leave the circle looking chosen", publisher.audience.isEmpty())

        // And nothing is reported to a circle that was never told.
        assertNull(publisher.onEvent(TripEvent.EtaUpdated, trip(), eta, null))
        assertEquals(0, gateway.reports)
    }

    @Test
    fun `unchoosing a circle mid-trip revokes it at once and leaves the others sharing`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.toggle(work, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)
        assertEquals(setOf(family, work), publisher.sharedWith)

        assertNull(publisher.toggle(family, liveTrip = trip()))
        assertEquals(listOf(TripId("trip_1") to family), gateway.revokes)
        assertEquals(setOf(work), publisher.sharedWith)
        assertEquals(setOf(work), publisher.audience)
        assertTrue("the trip is still shared with the other circle", publisher.isSharing)
    }

    @Test
    fun `a refused revocation keeps the circle chosen and says so`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)

        gateway.refuseRevoke = true
        val complaint = publisher.toggle(family, liveTrip = trip())
        assertEquals(TripSharePublisher.Complaint.RevokeFailed, complaint)
        assertEquals("the sharing is still on, so it must still look on", setOf(family), publisher.audience)
        assertEquals(setOf(family), publisher.sharedWith)
    }

    @Test
    fun `choosing a circle mid-trip shares the trip already under way`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)

        assertNull(publisher.toggle(work, liveTrip = trip()))
        assertEquals(2, gateway.starts.size)
        assertEquals(listOf(work), gateway.starts.last().second)
        assertEquals(setOf(family, work), publisher.sharedWith)
    }

    @Test
    fun `arriving ends the sharing`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)

        publisher.onEvent(TripEvent.Completed, trip(TripState.Completed), eta, null)
        assertFalse("a finished trip is not still being followed", publisher.isSharing)
        // A later event finds nobody to tell, so nothing more is sent about a trip that is over.
        val reportsAfterArrival = gateway.reports
        publisher.onEvent(TripEvent.EtaUpdated, trip(TripState.Completed), eta, null)
        assertEquals(reportsAfterArrival, gateway.reports)
    }

    @Test
    fun `cancelling ends the sharing just as arriving does`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)

        publisher.onEvent(TripEvent.Cancelled, trip(TripState.Cancelled), eta, null)
        assertFalse(publisher.isSharing)
    }

    @Test
    fun `a failed progress report is said out loud, and the sharing stands`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)

        gateway.refuseReport = true
        assertEquals(TripSharePublisher.Complaint.ShareFailed, publisher.onEvent(TripEvent.EtaUpdated, trip(), eta, null))
        assertTrue("one unsent report does not end the sharing", publisher.isSharing)
    }

    @Test
    fun `a new trip is shared with nobody, whatever the last one was shared with`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.toggle(family, liveTrip = null)
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)
        assertTrue(publisher.isSharing)

        publisher.reset()
        assertTrue(publisher.audience.isEmpty())
        assertFalse(publisher.isSharing)
        val startsBefore = gateway.starts.size
        publisher.onEvent(TripEvent.Started, trip(TripState.Started), eta, null)
        assertEquals("an audience is chosen per trip, never inherited", startsBefore, gateway.starts.size)
    }

    // ---- a trip to a gathering (docs/adr/0044) --------------------------------------------------

    private val eventDestination = NavigationDestination(
        label = "The community hall", coordinate = Coordinate(31.5500, 74.3500),
        source = DestinationSource.Event, gatheringId = "gathering_1"
    )

    private fun eventTrip(state: TripState = TripState.Active) = trip(state).copy(destination = eventDestination)

    @Test
    fun `a trip to a gathering is reported although no circle was chosen`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)

        assertNull(publisher.onEvent(TripEvent.Started, eventTrip(TripState.Started), eta, null))
        assertEquals("the server must hold the trip, or agreeing to be seen means nothing", 1, gateway.starts.size)

        assertNull(publisher.onEvent(TripEvent.EtaUpdated, eventTrip(), eta, null))
        assertEquals("and progress has to follow it, or the ETA freezes at the start", 1, gateway.reports)
    }

    @Test
    fun `being seen at a gathering is not being followed by a circle`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.onEvent(TripEvent.Started, eventTrip(TripState.Started), eta, null)

        assertEquals("no circle was chosen, so no circle share is opened", listOf(emptyList<CircleId>()), gateway.starts.map { it.second })
        assertTrue(publisher.sharedWith.isEmpty())
        assertFalse("the trip surface must not claim a circle is following this", publisher.isSharing)
    }

    @Test
    fun `a gathering trip that has finished stops reporting`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        publisher.onEvent(TripEvent.Started, eventTrip(TripState.Started), eta, null)
        publisher.onEvent(TripEvent.Completed, eventTrip(TripState.Completed), eta, null)
        val reportsAtArrival = gateway.reports

        publisher.onEvent(TripEvent.EtaUpdated, eventTrip(), eta, null)
        assertEquals("a finished journey has nothing further to say", reportsAtArrival, gateway.reports)
    }

    @Test
    fun `a journey to the same venue without the choice sends nothing`() = runTest {
        val gateway = Recording()
        val publisher = TripSharePublisher(gateway)
        // The same hall, but the person did not turn sharing on, so the destination carries no
        // gathering: this is an ordinary trip to a place and nobody is told about it.
        val unlinked = eventTrip(TripState.Started).copy(
            destination = NavigationDestination(
                label = "The community hall", coordinate = Coordinate(31.5500, 74.3500),
                source = DestinationSource.SavedPlace
            )
        )

        assertNull(publisher.onEvent(TripEvent.Started, unlinked, eta, null))
        assertTrue("no consent and no audience means no call at all", gateway.starts.isEmpty())
    }
}
