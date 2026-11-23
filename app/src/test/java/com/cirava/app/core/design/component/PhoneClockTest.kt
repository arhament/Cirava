package com.cirava.app.core.design.component

import com.cirava.app.features.planner.PlannerCopy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Planner times follow the phone's 12/24-hour choice once the activity has said what it is. */
class PhoneClockTest {

    private val lahore = ZoneId.of("Asia/Karachi")
    private val at = Instant.parse("2026-11-24T15:30:00Z") // 20:30 in Lahore
    private var locale: Locale = Locale.getDefault()

    @Before fun english() { locale = Locale.getDefault(); Locale.setDefault(Locale.US) }

    @After fun reset() { PhoneClock.is24Hour = null; Locale.setDefault(locale) }

    @Test
    fun `a 12-hour phone reads half past eight PM, a 24-hour phone reads twenty thirty`() {
        PhoneClock.is24Hour = false
        assertEquals("8:30 PM", PlannerCopy.timeOf(at, lahore))
        assertTrue(PlannerCopy.dateAndTimeOf(at, lahore).endsWith(", 8:30 PM"))
        PhoneClock.is24Hour = true
        assertEquals("20:30", PlannerCopy.timeOf(at, lahore))
        assertTrue(PlannerCopy.dateAndTimeOf(at, lahore).endsWith(", 20:30"))
    }

    @Test
    fun `unknown keeps the language's own default`() {
        PhoneClock.is24Hour = null
        assertTrue(PlannerCopy.timeOf(at, lahore).startsWith("8:30"))
    }
}
