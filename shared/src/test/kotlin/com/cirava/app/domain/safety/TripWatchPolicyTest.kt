package com.cirava.app.domain.safety

import java.time.Duration
import java.time.Instant
import org.junit.Test
import org.junit.Assert.assertEquals

class TripWatchPolicyTest {
    private val now = Instant.parse("2026-10-29T12:00:00Z")

    @Test
    fun `the deadline is the ETA plus a margin, never the ETA itself`() {
        assertEquals(now.plus(Duration.ofMinutes(50)), TripWatchPolicy.expectedUntil(now, now.plus(Duration.ofMinutes(20))))
    }

    @Test
    fun `no ETA yet still gives a real journey's worth of time`() {
        assertEquals(now.plus(Duration.ofMinutes(90)), TripWatchPolicy.expectedUntil(now, null))
    }

    @Test
    fun `an ETA already in the past is not trusted`() {
        assertEquals(TripWatchPolicy.expectedUntil(now, null), TripWatchPolicy.expectedUntil(now, now.minusSeconds(60)))
    }

    @Test
    fun `the deadline stays inside the bounds of every check-in`() {
        assertEquals(now.plus(SafetySession.MAX_DURATION), TripWatchPolicy.expectedUntil(now, now.plus(Duration.ofDays(3))))
    }

    @Test
    fun `the label is the destination, bounded and never empty`() {
        assertEquals("The clinic", TripWatchPolicy.label("  The clinic "))
        assertEquals("My destination", TripWatchPolicy.label("   "))
        assertEquals(SafetySession.MAX_LABEL_LENGTH, TripWatchPolicy.label("x".repeat(200)).length)
    }
}
