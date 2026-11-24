package com.cirava.app.data.planner

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

/** Gatherings made before 2026-11-23 are stored as "Z" although nobody chose UTC. */
class GatheringZonesTest {
    private val lahore = ZoneId.of("Asia/Karachi")

    @Test
    fun `a zone nobody chose is read as the reader's own`() {
        for (stored in listOf("Z", "UTC", "GMT", "Etc/UTC", "+00:00")) assertEquals(stored, lahore, GatheringZones.read(stored, lahore))
    }

    @Test
    fun `a place somebody planned in stays that place, London in winter included`() {
        assertEquals(ZoneId.of("Europe/London"), GatheringZones.read("Europe/London", lahore))
        assertEquals(ZoneId.of("America/New_York"), GatheringZones.read("America/New_York", lahore))
        assertEquals(ZoneId.of("+05:00"), GatheringZones.read("+05:00", lahore))
    }
}
