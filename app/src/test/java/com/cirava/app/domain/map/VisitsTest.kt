package com.cirava.app.domain.map

import com.cirava.app.domain.location.Coordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** Stops from a trail (2026-11-29): where somebody stayed, for how long, and nothing finer than they shared. */
class VisitsTest {
    private val t0 = Instant.parse("2026-11-29T08:00:00Z")
    private val home = Coordinate(33.7000, 73.0500)
    private val office = Coordinate(33.7300, 73.0900) // about 5 km away

    private fun at(min: Long, c: Coordinate, approximate: Boolean = false) = TrailPoint(t0.plusSeconds(min * 60), c, approximate)
    private fun north(c: Coordinate, metres: Double) = Coordinate(c.latitude + metres / 111_320.0, c.longitude)

    @Test
    fun `two stays with a drive between, newest first, each with when and how long`() {
        val trail = listOf(at(0, home), at(5, north(home, 30.0)), at(10, home), at(15, home), // home 08:00–08:15
            at(20, north(home, 2_500.0)), // driving
            at(30, office), at(35, office), at(40, north(office, 50.0)), at(55, office)) // office 08:30–08:55
        val stays = Visits.stays(trail)
        assertEquals(2, stays.size)
        assertEquals(t0.plusSeconds(30 * 60), stays[0].from); assertEquals(Duration.ofMinutes(25), stays[0].duration)
        assertEquals(t0, stays[1].from); assertEquals(Duration.ofMinutes(15), stays[1].duration)
        assertTrue(stays.none { it.approximate })
    }

    @Test
    fun `passing through is not a stop, and a lone point is not either`() {
        assertTrue(Visits.stays(listOf(at(0, home), at(5, home), at(10, office))).isEmpty())
        assertTrue(Visits.stays(listOf(at(0, home))).isEmpty())
        assertTrue(Visits.stays(emptyList()).isEmpty())
    }

    @Test
    fun `an approximate trail gives area-level stops, not street-level ones`() {
        // Blurred points jump around by hundreds of metres; they are one stop, and marked approximate.
        val trail = listOf(at(0, home, true), at(5, north(home, 600.0), true), at(10, north(home, -400.0), true), at(20, home, true))
        val stays = Visits.stays(trail)
        assertEquals(1, stays.size)
        assertTrue(stays.single().approximate)
        assertEquals(Duration.ofMinutes(20), stays.single().duration)
    }

    @Test
    fun `an unordered trail is read in time order`() {
        val trail = listOf(at(15, home), at(0, home), at(10, home), at(5, home))
        assertEquals(Duration.ofMinutes(15), Visits.stays(trail).single().duration)
    }
}
