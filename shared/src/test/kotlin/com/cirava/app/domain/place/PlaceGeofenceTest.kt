package com.cirava.app.domain.place

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The geofence evaluator, and in particular the jitter it has to absorb.
 *
 * The interesting cases are all negative: the fixes that must *not* produce a crossing. A test suite
 * that only proved "walking in reports an arrival" would pass against a single-radius evaluator that
 * reports fourteen arrivals while the phone sits on a kitchen table.
 */
class PlaceGeofenceTest {

    private val now = Instant.parse("2026-10-14T09:00:00Z")
    private val me = AccountId("acct-me")
    private val home = Coordinate(51.5074, -0.1278)
    private val policy = PlaceGeofencePolicy.InitialDefaults

    private fun place(id: String, at: Coordinate) = Place(
        id = PlaceId(id), owner = me, scope = PlaceScope.Private, name = id, coordinate = at,
        address = null, source = PlaceSource.UserCreated, createdAt = now, updatedAt = now
    )

    /** Metres north of [home], roughly: 1 degree of latitude is about 111,320 m. */
    private fun northOf(metres: Double) = Coordinate(home.latitude + metres / 111_320.0, home.longitude)

    private val places = listOf(place("home", home))

    @Test
    fun `the first evaluation adopts a state and announces nothing`() {
        // A phone launched at home has not witnessed an arrival, and must not claim one.
        val step = PlaceGeofence.step(places, home, accuracyMeters = 10f, now = now, previous = emptyMap(), policy = policy)
        assertEquals(mapOf(PlaceId("home") to PlaceOccupancy.Inside), step.occupancy)
        assertEquals(emptyList<PlaceGeofence.Crossing>(), step.transitions)
    }

    @Test
    fun `arriving reports one crossing, and staying reports no more`() {
        val away = PlaceGeofence.step(places, northOf(500.0), 10f, now, emptyMap(), policy)
        assertEquals(PlaceOccupancy.Outside, away.occupancy[PlaceId("home")])

        val arrived = PlaceGeofence.step(places, home, 10f, now, away.occupancy, policy)
        assertEquals(1, arrived.transitions.size)
        assertTrue(arrived.transitions.single().entered)

        // Still there, three fixes later: the rule must fire once per arrival, not once per sample.
        var state = arrived.occupancy
        repeat(3) {
            val again = PlaceGeofence.step(places, northOf(20.0), 10f, now, state, policy)
            assertEquals("a fix inside an occupied place is not a new arrival", emptyList<PlaceGeofence.Crossing>(), again.transitions)
            state = again.occupancy
        }
    }

    @Test
    fun `jitter across the enter radius does not leave the place`() {
        // The failure this exists to prevent. Inside, then a fix at 150 m -- past the 120 m enter
        // radius but short of the 220 m exit radius -- then inside again. A single-radius evaluator
        // calls that a departure and a second arrival; this one calls it nothing at all.
        var state = PlaceGeofence.step(places, home, 10f, now, emptyMap(), policy).occupancy
        val drift = listOf(150.0, 130.0, 180.0, 125.0, 90.0)
        for (metres in drift) {
            val step = PlaceGeofence.step(places, northOf(metres), 10f, now, state, policy)
            assertEquals("a fix at ${metres}m is inside the hysteresis band", emptyList<PlaceGeofence.Crossing>(), step.transitions)
            assertEquals(PlaceOccupancy.Inside, step.occupancy[PlaceId("home")])
            state = step.occupancy
        }
    }

    @Test
    fun `leaving needs the larger radius, and then reports exactly one departure`() {
        var state = PlaceGeofence.step(places, home, 10f, now, emptyMap(), policy).occupancy
        val left = PlaceGeofence.step(places, northOf(300.0), 10f, now, state, policy)
        assertEquals(1, left.transitions.size)
        assertTrue("that is a departure", !left.transitions.single().entered)

        state = left.occupancy
        val further = PlaceGeofence.step(places, northOf(900.0), 10f, now, state, policy)
        assertEquals("going further away is not a second departure", emptyList<PlaceGeofence.Crossing>(), further.transitions)
    }

    @Test
    fun `a fix too vague to place changes nothing and is not treated as a departure`() {
        // A tunnel, or an indoor fix with a 300 m error. The phone has not left home; it has stopped
        // being able to tell. Clearing the state here would announce a departure that never happened.
        val inside = PlaceGeofence.step(places, home, 10f, now, emptyMap(), policy).occupancy
        val vague = PlaceGeofence.step(places, northOf(5_000.0), accuracyMeters = 300f, now = now, previous = inside, policy = policy)
        assertEquals(inside, vague.occupancy)
        assertEquals(emptyList<PlaceGeofence.Crossing>(), vague.transitions)
    }

    @Test
    fun `a deleted place stops being tracked`() {
        val inside = PlaceGeofence.step(places, home, 10f, now, emptyMap(), policy).occupancy
        val step = PlaceGeofence.step(emptyList(), home, 10f, now, inside, policy)
        assertEquals("nothing is remembered about a place that is gone", emptyMap<PlaceId, PlaceOccupancy>(), step.occupancy)
        assertEquals(emptyList<PlaceGeofence.Crossing>(), step.transitions)
    }

    @Test
    fun `several places are evaluated independently`() {
        val work = place("work", northOf(1_000.0))
        val both = listOf(place("home", home), work)
        val atHome = PlaceGeofence.step(both, home, 10f, now, emptyMap(), policy).occupancy
        assertEquals(PlaceOccupancy.Inside, atHome[PlaceId("home")])
        assertEquals(PlaceOccupancy.Outside, atHome[PlaceId("work")])

        val atWork = PlaceGeofence.step(both, northOf(1_000.0), 10f, now, atHome, policy)
        assertEquals("one departure and one arrival, in one step", 2, atWork.transitions.size)
        assertEquals(setOf(PlaceId("home"), PlaceId("work")), atWork.transitions.map { it.placeId }.toSet())
        assertTrue(atWork.transitions.single { it.placeId == PlaceId("work") }.entered)
        assertTrue(!atWork.transitions.single { it.placeId == PlaceId("home") }.entered)
    }

    @Test
    fun `the policy refuses a configuration with no hysteresis`() {
        // The band is the defence. A policy whose radii are equal has none, and would be the storm.
        val failed = runCatching { PlaceGeofencePolicy(enterMeters = 100.0, exitMeters = 100.0) }
        assertTrue("equal radii must be refused at construction", failed.isFailure)
    }
}
