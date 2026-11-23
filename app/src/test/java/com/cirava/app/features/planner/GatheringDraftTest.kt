package com.cirava.app.features.planner

import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/**
 * Choosing a venue keeps everything typed so far. It used to replace the whole draft with
 * `GatheringDraft(venue = venue)`, and the screen kept the rest in a `remember` that the venue picker
 * discarded — so the name went blank and the date fell back to today.
 */
class GatheringDraftTest {

    private val typed = GatheringDraft(
        title = "Eid dinner", date = LocalDate.of(2026, 12, 5), time = LocalTime.of(20, 30),
        allDay = false, invited = setOf("acct-sara"), pickingOnMap = true
    )
    private val dera = Venue("Dera", Coordinate(31.52, 74.35), null, VenueSource.MapPoint)

    @Test
    fun `a chosen venue leaves the name, the day, the time and the invitations alone`() {
        val after = typed.withVenue(dera)
        assertEquals(dera, after.venue)
        assertEquals(typed.copy(venue = dera, pickingOnMap = false, pickedPoint = null), after)
        assertFalse("the map stops answering the picker", after.pickingOnMap)
    }

    @Test
    fun `removing the venue removes only the venue`() {
        val after = typed.withVenue(dera).withoutVenue()
        assertNull(after.venue)
        assertEquals("Eid dinner", after.title)
        assertEquals(LocalDate.of(2026, 12, 5), after.date)
        assertEquals(LocalTime.of(20, 30), after.time)
        assertEquals(setOf("acct-sara"), after.invited)
    }
}
