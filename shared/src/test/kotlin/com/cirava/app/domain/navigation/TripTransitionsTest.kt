package com.cirava.app.domain.navigation

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** The whole state machine as a table: every edge is either listed as legal or proven illegal. */
class TripTransitionsTest {

    private val now = Instant.parse("2026-09-25T09:00:00Z")
    private val me = AccountId("acct_me")
    private val here = Coordinate(31.5204, 74.3587)
    private val there = Coordinate(31.5497, 74.3436)
    private val destination = NavigationDestination.atPoint(there, "Office")

    private fun route() = RoutePlan(
        id = RouteId("r1"), origin = here, destination = destination, mode = TravelMode.Drive,
        distanceMeters = 5200, duration = Duration.ofMinutes(14),
        polyline = Polyline.encode(listOf(here, there)), computedAt = now
    )

    private fun trip(state: TripState = TripState.Planned, startedAt: Instant? = null, endedAt: Instant? = null) = Trip(
        id = TripId("t1"), subject = me, destination = destination, route = route(),
        state = state, plannedAt = now, startedAt = startedAt, endedAt = endedAt
    )

    private val legal: Set<Pair<TripState, TripState>> = setOf(
        TripState.Planned to TripState.Started,
        TripState.Planned to TripState.Cancelled,
        TripState.Planned to TripState.Failed,
        TripState.Started to TripState.Active,
        TripState.Started to TripState.Arriving,
        TripState.Started to TripState.Cancelled,
        TripState.Started to TripState.Abandoned,
        TripState.Started to TripState.Failed,
        TripState.Active to TripState.Arriving,
        TripState.Active to TripState.Completed,
        TripState.Active to TripState.Cancelled,
        TripState.Active to TripState.Abandoned,
        TripState.Active to TripState.Failed,
        TripState.Arriving to TripState.Completed,
        TripState.Arriving to TripState.Active,
        TripState.Arriving to TripState.Cancelled,
        TripState.Arriving to TripState.Abandoned,
        TripState.Arriving to TripState.Failed
    )

    @Test
    fun `every edge in the machine is exactly the table above`() {
        TripState.entries.forEach { from ->
            TripState.entries.forEach { to ->
                val expected = (from to to) in legal
                assertEquals("$from -> $to", expected, TripTransitions.canTransition(from, to))
            }
        }
    }

    @Test
    fun `terminal states go nowhere`() {
        listOf(TripState.Completed, TripState.Cancelled, TripState.Abandoned, TripState.Failed).forEach { terminal ->
            assertTrue(terminal.isTerminal)
            TripState.entries.forEach { to -> assertFalse("$terminal -> $to", TripTransitions.canTransition(terminal, to)) }
        }
    }

    @Test
    fun `only started, active and arriving are live`() {
        assertEquals(
            setOf(TripState.Started, TripState.Active, TripState.Arriving),
            TripState.entries.filter { it.isLive }.toSet()
        )
    }

    @Test
    fun `starting records the moment and finishing records the end`() {
        val started = trip().transitionTo(TripState.Started, now.plusSeconds(5))
        assertNotNull(started)
        assertEquals(now.plusSeconds(5), started!!.startedAt)
        assertNull(started.endedAt)

        val active = started.transitionTo(TripState.Active, now.plusSeconds(30))!!
        val completed = active.transitionTo(TripState.Completed, now.plusSeconds(900))!!
        assertEquals(now.plusSeconds(900), completed.endedAt)
        assertEquals(now.plusSeconds(5), completed.startedAt)
        assertEquals(Duration.ofSeconds(895), completed.elapsedAt(now.plusSeconds(4000)))
    }

    @Test
    fun `an invalid edge is refused rather than forced`() {
        assertNull(trip().transitionTo(TripState.Completed, now))
        assertNull(trip().transitionTo(TripState.Active, now))
        val done = trip(TripState.Cancelled, endedAt = now)
        assertNull(done.transitionTo(TripState.Started, now))
    }

    @Test
    fun `cancelling before departure needs no start time`() {
        val cancelled = trip().transitionTo(TripState.Cancelled, now.plusSeconds(10))!!
        assertNull(cancelled.startedAt)
        assertEquals(now.plusSeconds(10), cancelled.endedAt)
        assertEquals(Duration.ZERO, cancelled.elapsedAt(now.plusSeconds(500)))
    }

    @Test
    fun `a reroute replaces the route and keeps the trip`() {
        val active = trip().transitionTo(TripState.Started, now)!!.transitionTo(TripState.Active, now)!!
        val later = now.plusSeconds(600)
        val fresh = route().copy(id = RouteId("r2"), distanceMeters = 6100, computedAt = later)
        val rerouted = active.following(fresh, later)
        assertEquals(TripId("t1"), rerouted.id)
        assertEquals(RouteId("r2"), rerouted.route.id)
        assertEquals(1, rerouted.rerouteCount)
        assertEquals(later, rerouted.routeComputedAt)
        assertEquals(active.state, rerouted.state)
        assertEquals(active.startedAt, rerouted.startedAt)
    }

    @Test
    fun `impossible trips cannot be constructed`() {
        // Live without a start.
        assertThrows(IllegalArgumentException::class.java) { trip(TripState.Active) }
        // Finished without an end.
        assertThrows(IllegalArgumentException::class.java) { trip(TripState.Completed, startedAt = now) }
        // Planned yet already started.
        assertThrows(IllegalArgumentException::class.java) { trip(TripState.Planned, startedAt = now) }
        // Ending before beginning.
        assertThrows(IllegalArgumentException::class.java) { trip(TripState.Completed, startedAt = now, endedAt = now.minusSeconds(1)) }
        // A route to somewhere else entirely.
        assertThrows(IllegalArgumentException::class.java) {
            Trip(
                id = TripId("t2"), subject = me, destination = destination,
                route = route().copy(destination = NavigationDestination.atPoint(Coordinate(10.0, 10.0))),
                plannedAt = now
            )
        }
    }

    @Test
    fun `a trip never prints a coordinate`() {
        val printed = trip().toString()
        assertTrue(printed, printed.contains("Office"))
        assertFalse(printed, printed.contains("31.5"))
        assertFalse(printed, printed.contains("74.3"))
    }
}
