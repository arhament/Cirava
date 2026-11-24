package com.cirava.app.features.automation

import com.cirava.app.domain.automation.AutomationCondition
import com.cirava.app.domain.automation.AutomationTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalTime

class AutomationTimesTest {
    private val zone = "Asia/Karachi"

    @Test
    fun `any time can be chosen, every day, in this phone's zone`() {
        assertEquals(
            AutomationTrigger.AtTime(LocalTime.of(6, 45), DayOfWeek.entries.toSet(), zone),
            AutomationTimes.trigger(null, LocalTime.of(6, 45), zone)
        )
    }

    @Test
    fun `changing the time of a rule keeps the days and the zone it was written in`() {
        val weekend = AutomationTrigger.AtTime(LocalTime.of(8, 0), setOf(DayOfWeek.SATURDAY), "Europe/London")
        assertEquals(weekend.copy(time = LocalTime.of(9, 15)), AutomationTimes.trigger(weekend, LocalTime.of(9, 15), zone))
        assertEquals(zone, AutomationTimes.trigger(AutomationTrigger.TripStarts, LocalTime.NOON, zone).zone)
    }

    @Test
    fun `after a time means until midnight, and after midnight is no condition`() {
        assertEquals(AutomationCondition.TimeWindow(LocalTime.of(21, 30), LocalTime.MIDNIGHT, zone), AutomationTimes.after(LocalTime.of(21, 30), zone))
        assertNull(AutomationTimes.after(LocalTime.MIDNIGHT, zone))
    }
}
