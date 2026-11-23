package com.cirava.app.features.planner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

class GatheringScheduleTest {

    private val karachi = ZoneId.of("Asia/Karachi")

    private fun at(local: String): Instant = java.time.LocalDateTime.parse(local).atZone(karachi).toInstant()

    @Test
    fun `a 12-hour clock says AM or PM, a 24-hour clock does not need to`() {
        assertEquals("7:00 PM", GatheringSchedule.formatTime(LocalTime.of(19, 0), is24Hour = false, Locale.US))
        assertEquals("7:00 AM", GatheringSchedule.formatTime(LocalTime.of(7, 0), is24Hour = false, Locale.US))
        assertEquals("12:30 AM", GatheringSchedule.formatTime(LocalTime.of(0, 30), is24Hour = false, Locale.US))
        assertEquals("19:00", GatheringSchedule.formatTime(LocalTime.of(19, 0), is24Hour = true, Locale.US))
        assertEquals("07:05", GatheringSchedule.formatTime(LocalTime.of(7, 5), is24Hour = true, Locale.US))
    }

    @Test
    fun `the window is the time the screen showed, in the reader's own zone`() {
        val (start, end) = GatheringSchedule.window(LocalDate.of(2026, 10, 3), LocalTime.of(7, 30), allDay = false, karachi)
        // 07:30 in Karachi is 02:30 UTC: an AM choice stays AM.
        assertEquals(Instant.parse("2026-10-03T02:30:00Z"), start)
        assertEquals(Instant.parse("2026-10-03T03:30:00Z"), end)

        val (dayStart, dayEnd) = GatheringSchedule.window(LocalDate.of(2026, 10, 3), LocalTime.of(7, 30), allDay = true, karachi)
        assertEquals(Instant.parse("2026-10-02T19:00:00Z"), dayStart)
        assertNull(dayEnd)
    }

    @Test
    fun `a time that has already passed is in the past, and an all-day gathering today is not`() {
        val now = at("2026-11-23T20:00")
        val today = LocalDate.of(2026, 11, 23)
        assertTrue(GatheringSchedule.isPast(today, LocalTime.of(19, 0), allDay = false, karachi, now))
        assertTrue(GatheringSchedule.isPast(today, LocalTime.of(20, 0), allDay = false, karachi, now))
        assertFalse(GatheringSchedule.isPast(today, LocalTime.of(21, 0), allDay = false, karachi, now))
        assertFalse(GatheringSchedule.isPast(today, LocalTime.of(9, 0), allDay = true, karachi, now))
        assertTrue(GatheringSchedule.isPast(today.minusDays(1), LocalTime.of(9, 0), allDay = true, karachi, now))
    }

    @Test
    fun `a new gathering starts this evening, or tomorrow evening once this one is close or gone`() {
        assertEquals(LocalDate.of(2026, 11, 23), GatheringSchedule.initialDate(at("2026-11-23T10:00"), karachi))
        assertEquals(LocalDate.of(2026, 11, 23), GatheringSchedule.initialDate(at("2026-11-23T00:10"), karachi))
        assertEquals(LocalDate.of(2026, 11, 24), GatheringSchedule.initialDate(at("2026-11-23T18:45"), karachi))
        assertEquals(LocalDate.of(2026, 11, 24), GatheringSchedule.initialDate(at("2026-11-23T23:50"), karachi))
        // And never a default that is already blocked as past.
        listOf("2026-11-23T00:10", "2026-11-23T10:00", "2026-11-23T18:29", "2026-11-23T18:45", "2026-11-23T23:50").forEach {
            val now = at(it)
            assertFalse(it, GatheringSchedule.isPast(GatheringSchedule.initialDate(now, karachi), GatheringSchedule.EVENING, false, karachi, now))
        }
    }

    @Test
    fun `the date picker's UTC midnights round-trip to the same date`() {
        val date = LocalDate.of(2026, 12, 31)
        assertEquals(date, GatheringSchedule.fromPickerMillis(GatheringSchedule.toPickerMillis(date)))
    }

    @Test
    fun `a gathering in the past is blocked with a reason, after the circle and the name`() {
        fun id(text: com.cirava.app.core.text.UiText?) = (text as? com.cirava.app.core.text.UiText.Res)?.id
        assertNull(PlannerVenueCopy.blocker(hasTitle = true, hasCircle = true, inPast = false))
        assertEquals(com.cirava.app.R.string.planner_venue_blocker_in_past, id(PlannerVenueCopy.blocker(hasTitle = true, hasCircle = true, inPast = true)))
        assertEquals(com.cirava.app.R.string.planner_venue_blocker_has_title, id(PlannerVenueCopy.blocker(hasTitle = false, hasCircle = true, inPast = true)))
    }
}
