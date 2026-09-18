package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LocationTelemetryTest {

    private val t0 = Instant.parse("2026-09-16T10:00:00Z")

    private fun sample(capturedAt: Instant, latencyMillis: Long = 0) = LocationSample(
        coordinate = Coordinate(1.0, 2.0),
        capturedAt = capturedAt,
        receivedAt = capturedAt.plusMillis(latencyMillis),
        accuracyMeters = null, altitudeMeters = null, speedMps = null, bearingDegrees = null,
        source = LocationSource.Unknown, accuracyMode = LocationAccuracyMode.Precise
    )

    @Test
    fun `empty telemetry reports nothing rather than zeros`() {
        assertEquals(LocationTelemetry.Snapshot.Empty, LocationTelemetry().snapshot())
        assertNull(LocationTelemetry.Snapshot.Empty.medianInterval)
    }

    @Test
    fun `one sample is a count with no interval`() {
        val t = LocationTelemetry()
        t.record(sample(t0, latencyMillis = 250))
        val s = t.snapshot()
        assertEquals(1, s.sampleCount)
        assertNull(s.lastInterval)
        assertEquals(250.milliseconds, s.medianLatency)
    }

    @Test
    fun `intervals are between captures and the median is the middle value`() {
        val t = LocationTelemetry()
        t.record(sample(t0))
        t.record(sample(t0.plusSeconds(5)))
        t.record(sample(t0.plusSeconds(6)))    // 1 s
        t.record(sample(t0.plusSeconds(16)))   // 10 s
        val s = t.snapshot()
        assertEquals(4, s.sampleCount)
        assertEquals(10.seconds, s.lastInterval)
        assertEquals(10.seconds, s.maxInterval)
        assertEquals(5.seconds, s.medianInterval)
    }

    @Test
    fun `an out-of-order redelivery is not recorded as a negative interval`() {
        val t = LocationTelemetry()
        t.record(sample(t0.plusSeconds(10)))
        t.record(sample(t0))
        assertNull(t.snapshot().lastInterval)
    }

    @Test
    fun `the window bounds memory and reset clears everything`() {
        val t = LocationTelemetry(window = 2)
        repeat(10) { i -> t.record(sample(t0.plusSeconds(i.toLong()))) }
        assertEquals(10, t.snapshot().sampleCount)
        assertEquals(1.seconds, t.snapshot().maxInterval)
        t.reset()
        assertEquals(LocationTelemetry.Snapshot.Empty, t.snapshot())
    }

    @Test
    fun `a snapshot carries no coordinate`() {
        val t = LocationTelemetry()
        t.record(sample(t0))
        val printed = t.snapshot().toString()
        assertFalse(printed.contains("1.0"))
        assertFalse(printed.contains("Coordinate"))
    }
}
