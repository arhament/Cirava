package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The sample's invariants, failure paths first. Every rejection here is a position
 * that must never exist in the domain, not a value to be repaired.
 */
class LocationSampleTest {

    private val t0 = Instant.parse("2026-09-16T10:00:00Z")

    private fun sample(
        capturedAt: Instant = t0,
        receivedAt: Instant = t0,
        accuracy: Float? = 12f,
        speed: Float? = null,
        bearing: Float? = null,
        altitude: Double? = null
    ) = LocationSample(
        coordinate = Coordinate(24.8607, 67.0011),
        capturedAt = capturedAt,
        receivedAt = receivedAt,
        accuracyMeters = accuracy,
        altitudeMeters = altitude,
        speedMps = speed,
        bearingDegrees = bearing,
        source = LocationSource.Unknown,
        accuracyMode = LocationAccuracyMode.Precise
    )

    // ---- Coordinate -----------------------------------------------------------------

    @Test
    fun `latitude outside minus90 to 90 is rejected, not clamped`() {
        assertThrows(IllegalArgumentException::class.java) { Coordinate(90.0001, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Coordinate(-90.0001, 0.0) }
    }

    @Test
    fun `longitude outside minus180 to 180 is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { Coordinate(0.0, 180.0001) }
        assertThrows(IllegalArgumentException::class.java) { Coordinate(0.0, -180.0001) }
    }

    @Test
    fun `NaN and infinity are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { Coordinate(Double.NaN, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Coordinate(0.0, Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { Coordinate(Double.POSITIVE_INFINITY, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Coordinate(0.0, Double.NEGATIVE_INFINITY) }
    }

    @Test
    fun `the boundaries themselves are valid`() {
        Coordinate(90.0, 180.0)
        Coordinate(-90.0, -180.0)
        Coordinate(0.0, 0.0)
    }

    @Test
    fun `a coordinate never prints itself`() {
        val c = Coordinate(24.8607, 67.0011)
        assertFalse(c.toString().contains("24.86"))
        assertFalse(c.toString().contains("67.00"))
    }

    @Test
    fun `a sample never prints its coordinate either`() {
        val s = sample().toString()
        assertFalse(s.contains("24.86"))
        assertFalse(s.contains("67.00"))
    }

    // ---- timestamps -----------------------------------------------------------------

    @Test
    fun `captured after received is impossible and rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            sample(capturedAt = t0.plusSeconds(1), receivedAt = t0)
        }
    }

    @Test
    fun `age is measured from capture, not receipt`() {
        val s = sample(capturedAt = t0, receivedAt = t0.plusSeconds(8))
        // Received 8 s after capture, read 2 s after receipt: the fix is 10 s old, not 2.
        assertEquals(10.seconds, s.age(t0.plusSeconds(10)))
        assertEquals(8.seconds, s.transitLatency)
    }

    @Test
    fun `age never goes negative when the clock runs backwards`() {
        val s = sample(capturedAt = t0, receivedAt = t0)
        assertEquals(0.seconds, s.age(t0.minusSeconds(30)))
    }

    // ---- optional fields ------------------------------------------------------------

    @Test
    fun `a missing accuracy stays null and is never invented`() {
        assertNull(sample(accuracy = null).accuracyMeters)
    }

    @Test
    fun `zero or negative accuracy is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { sample(accuracy = 0f) }
        assertThrows(IllegalArgumentException::class.java) { sample(accuracy = -1f) }
        assertThrows(IllegalArgumentException::class.java) { sample(accuracy = Float.NaN) }
    }

    @Test
    fun `speed cannot be negative and bearing must be within 0 to 360`() {
        assertThrows(IllegalArgumentException::class.java) { sample(speed = -0.1f) }
        assertThrows(IllegalArgumentException::class.java) { sample(bearing = 360f) }
        assertThrows(IllegalArgumentException::class.java) { sample(bearing = -1f) }
        assertThrows(IllegalArgumentException::class.java) { sample(altitude = Double.NaN) }
        assertEquals(0f, sample(bearing = 0f).bearingDegrees)
    }

    // ---- TimestampPolicy -------------------------------------------------------------

    private val policy = TimestampPolicy.InitialDefaults

    @Test
    fun `capturedAt is derived from the monotonic delta`() {
        val r = policy.resolve(receivedAt = t0, elapsedSinceCaptureNanos = 8_000_000_000, reportedCapturedAt = t0.minusSeconds(8))
        assertEquals(t0.minusSeconds(8), r!!.capturedAt)
        assertFalse(r.clockSkewSuspected)
    }

    @Test
    fun `a fix from the future is rejected, never given a timestamp`() {
        assertNull(policy.resolve(receivedAt = t0, elapsedSinceCaptureNanos = -1, reportedCapturedAt = t0))
    }

    @Test
    fun `wall clock disagreeing with the monotonic clock is flagged, not trusted`() {
        // Monotonic says the fix is 8 s old; the provider's wall-clock stamp says 10 min old.
        val r = policy.resolve(receivedAt = t0, elapsedSinceCaptureNanos = 8_000_000_000, reportedCapturedAt = t0.minus(10.minutes.inWholeSeconds, java.time.temporal.ChronoUnit.SECONDS))
        assertTrue(r!!.clockSkewSuspected)
        // The monotonic derivation still wins for the age.
        assertEquals(t0.minusSeconds(8), r.capturedAt)
    }

    @Test
    fun `skew within tolerance is not flagged`() {
        val r = policy.resolve(receivedAt = t0, elapsedSinceCaptureNanos = 0, reportedCapturedAt = t0.minusSeconds(59))
        assertFalse(r!!.clockSkewSuspected)
    }

    @Test
    fun `a missing provider timestamp cannot be skew`() {
        assertFalse(policy.resolve(t0, 0, null)!!.clockSkewSuspected)
    }
}
