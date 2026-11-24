package com.cirava.app.features.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Opening the form on a gathering that exists: it says what the gathering says, and changes nothing by itself. */
class GatheringEditTest {
    private val lahore = ZoneId.of("Asia/Karachi")
    private val start = Instant.parse("2026-12-04T14:30:00Z") // 7:30 pm in Lahore

    private fun view(allDay: Boolean = false, end: Instant? = start.plus(Duration.ofMinutes(150)), venue: Venue? = null) = GatheringView(
        Gathering(
            id = GatheringId("g1"), circleId = CircleId("c1"), host = AccountId("me"), title = "Dinner",
            window = TimeWindow(start, end, lahore, allDay), venue = venue,
            createdAt = start.minusSeconds(100), updatedAt = start.minusSeconds(50)
        ),
        null, RsvpSummary(0, 0, 0, 0)
    )

    @Test
    fun `the form holds the gathering's name, day, time, zone, length and version`() {
        val d = GatheringDraft.of(view())
        assertEquals("Dinner", d.title)
        assertEquals(LocalDate.of(2026, 12, 4), d.date)
        assertEquals(LocalTime.of(19, 30), d.time)
        assertEquals(lahore, d.zone)
        assertEquals(Duration.ofMinutes(150), d.length)
        assertEquals(GatheringId("g1"), d.editing)
        assertEquals(start.minusSeconds(50), d.seen)
    }

    @Test
    fun `saving it untouched is the same moment and the same length, not an hour`() {
        val d = GatheringDraft.of(view())
        val (s, e) = GatheringSchedule.window(d.date!!, d.time!!, d.allDay, d.zone!!, d.length!!)
        assertEquals(start, s)
        assertEquals(start.plus(Duration.ofMinutes(150)), e)
    }

    @Test
    fun `an all-day gathering has no time to hold, and a venue removed is known to have been there`() {
        assertNull(GatheringDraft.of(view(allDay = true, end = null)).time)
        val venue = Venue("The park", Coordinate(31.5, 74.3), null, VenueSource.MapPoint)
        val d = GatheringDraft.of(view(venue = venue)).withoutVenue()
        assertNull(d.venue)
        assertTrue(d.hadVenue)
    }

    @Test
    fun `choosing a venue while editing keeps what is being edited`() {
        val venue = Venue("The park", Coordinate(31.5, 74.3), null, VenueSource.MapPoint)
        val d = GatheringDraft.of(view()).withVenue(venue)
        assertEquals(GatheringId("g1"), d.editing)
        assertEquals("Dinner", d.title)
    }
}
