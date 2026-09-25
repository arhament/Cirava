package com.cirava.app.domain.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * Guidance as the domain sees it: an offer to navigate is made only when navigation is
 * genuinely possible, and a live figure from the navigator becomes an ETA that ages like
 * every other ETA in Cirava.
 */
class GuidanceTest {

    private val now = Instant.parse("2026-09-25T09:00:00Z")

    @Test
    fun `start is offered only when the provider is actually ready`() {
        GuidanceAvailability.entries.forEach { availability ->
            val status = GuidanceStatus(availability)
            assertEquals(
                "$availability must only offer start when ready",
                availability == GuidanceAvailability.Ready,
                status.canStart
            )
        }
    }

    @Test
    fun `guidance in progress is never offered again`() {
        val guiding = GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Guiding)
        val preparing = GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Preparing)
        assertTrue(guiding.isGuiding)
        assertTrue(preparing.isGuiding)
        assertFalse(guiding.canStart)
        assertFalse(preparing.canStart)
        // Arrived and stopped are not "guiding", so a new journey may be offered.
        assertTrue(GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Arrived).canStart)
        assertTrue(GuidanceStatus(GuidanceAvailability.Ready, GuidanceState.Stopped).canStart)
    }

    @Test
    fun `the navigator's own figure becomes an eta that ages like any other`() {
        val progress = GuidanceProgress(Duration.ofMinutes(12), 5_400, TrafficDelay.Medium, reportedAt = now)
        val eta = progress.toEta(now)
        assertEquals(EtaSource.LiveRoute, eta.source)
        assertEquals(now.plus(Duration.ofMinutes(12)), eta.arrivalAt)
        assertTrue(eta.isPresentable(now.plusSeconds(60)))
        // The same guarantee as every other ETA: past the aging window it stops being shown as a time.
        assertFalse(eta.isPresentable(now.plusSeconds(3600)))
    }

    @Test
    fun `traffic is words, never an unexplained number`() {
        assertEquals("", TrafficDelay.Unknown.label)
        assertEquals("Traffic is light", TrafficDelay.Light.label)
        assertEquals("Some traffic", TrafficDelay.Medium.label)
        assertEquals("Heavy traffic", TrafficDelay.Heavy.label)
    }

    @Test
    fun `progress cannot be negative`() {
        assertThrows(IllegalArgumentException::class.java) {
            GuidanceProgress(Duration.ofSeconds(-1), 10, reportedAt = now)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuidanceProgress(Duration.ofMinutes(1), -5, reportedAt = now)
        }
    }

    @Test
    fun `a progress reading never prints a destination or a position`() {
        val printed = GuidanceProgress(Duration.ofMinutes(3), 900, TrafficDelay.Heavy, now).toString()
        assertTrue(printed, printed.contains("remaining"))
        assertFalse(printed, printed.contains("31."))
    }
}
