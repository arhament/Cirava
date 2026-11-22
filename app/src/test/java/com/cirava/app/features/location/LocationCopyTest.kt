package com.cirava.app.features.location

import com.cirava.app.testing.en
import com.cirava.app.core.text.raw
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationCaveat
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationTruth
import com.cirava.app.domain.location.PermissionNeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The words must claim exactly what the truth says. */
class LocationCopyTest {

    private val now = Instant.parse("2026-09-16T10:00:00Z")

    private fun sample(ageSeconds: Long, mode: LocationAccuracyMode = LocationAccuracyMode.Precise, accuracy: Float? = 120f) = LocationSample(
        coordinate = Coordinate(24.8607, 67.0011),
        capturedAt = now.minusSeconds(ageSeconds), receivedAt = now.minusSeconds(ageSeconds),
        accuracyMeters = accuracy, altitudeMeters = null, speedMps = null, bearingDegrees = null,
        source = LocationSource.Unknown, accuracyMode = mode
    )

    @Test
    fun `age is never rounded to just now`() {
        assertEquals("0s ago", LocationCopy.age(0.seconds).en())
        assertEquals("12s ago", LocationCopy.age(12.seconds).en())
        assertEquals("18 min ago", LocationCopy.age(18.minutes + 40.seconds).en())
        assertEquals("2h 5m ago", LocationCopy.age(2.hours + 5.minutes).en())
        assertEquals("3d ago", LocationCopy.age(3.days + 1.hours).en())
        assertFalse(LocationCopy.age(1.seconds).en().contains("now"))
    }

    @Test
    fun `an approximate position is named approximate, never described as a place`() {
        val p = LocationCopy.present(LocationTruth.Positioned(sample(240, LocationAccuracyMode.Approximate), LocationFreshness.Recent, false, emptySet()), now)
        assertEquals("Approximate location", p.headline.en())
        assertEquals(120f, p.accuracyRadiusMeters)
        assertEquals("4 min ago", p.ageLabel?.en())
        assertEquals(LocationAccuracyMode.Approximate, p.accuracyMode)
    }

    @Test
    fun `a missing accuracy is said to be unknown, not invented`() {
        val p = LocationCopy.present(LocationTruth.Positioned(sample(1, accuracy = null), LocationFreshness.Live, false, emptySet()), now)
        assertNull(p.accuracyRadiusMeters)
        assertFalse(p.detail?.en()!!.contains("~"))
    }

    @Test
    fun `a last-known position is labelled last-known and never live`() {
        val p = LocationCopy.present(LocationTruth.Positioned(sample(18 * 60), LocationFreshness.Aging, true, emptySet()), now)
        assertEquals("Last known position", p.headline.en())
        assertTrue(p.isLastKnown)
        assertTrue(p.detail?.en()!!.contains("Not from this session"))
        assertFalse(p.headline.en().contains("Live", ignoreCase = true))
    }

    @Test
    fun `idle with a cached position shows it with its age instead of hiding it`() {
        val p = LocationCopy.present(LocationTruth.Idle(sample(18 * 60), LocationFreshness.Aging, emptySet()), now)
        assertEquals("Not collecting location", p.headline.en())
        assertTrue(p.detail?.en()!!.contains("18 min ago"))
        assertTrue(p.isLastKnown)
        assertFalse(p.isCollecting)
        assertEquals(LocationRemediation.StartCollecting, p.remediation)
    }

    @Test
    fun `permission states offer the only remediation that can work`() {
        val ask = LocationCopy.present(LocationTruth.PermissionRequired(PermissionNeed.CanAsk, emptySet()), now)
        assertEquals(LocationRemediation.RequestPermission, ask.remediation)
        val settings = LocationCopy.present(LocationTruth.PermissionRequired(PermissionNeed.DeniedPermanently, emptySet()), now)
        assertEquals(LocationRemediation.OpenAppSettings, settings.remediation)
        assertTrue(settings.detail?.en()!!.contains("no longer asking"))
        assertNull(ask.coordinate)
    }

    @Test
    fun `services disabled points at the phone setting and blames nobody`() {
        val p = LocationCopy.present(LocationTruth.ServicesDisabled(emptySet()), now)
        assertEquals(LocationRemediation.OpenLocationSettings, p.remediation)
        assertTrue(p.detail?.en()!!.contains("isn't about Cirava's permission"))
    }

    @Test
    fun `caveats become sentences and are listed alongside the state`() {
        val p = LocationCopy.present(LocationTruth.Acquiring(null, null, setOf(LocationCaveat.MockedLocation, LocationCaveat.PowerSaveMode)), now)
        assertEquals("Getting a fix…", p.headline.en())
        assertEquals(2, p.caveats.size)
        assertTrue(p.caveats.any { it.en().contains("mock", ignoreCase = true) })
        assertTrue(p.isCollecting)
    }

    @Test
    fun `no presentation text ever contains the coordinate`() {
        val truths = listOf(
            LocationTruth.Positioned(sample(1), LocationFreshness.Live, false, emptySet()),
            LocationTruth.Idle(sample(1), LocationFreshness.Live, emptySet()),
            LocationTruth.Failed("X", sample(1), LocationFreshness.Live, emptySet())
        )
        truths.map { LocationCopy.present(it, now) }.forEach { p ->
            val text = listOfNotNull(p.headline.en(), p.detail?.en()) + p.caveats.map { it.en() }
            assertFalse(text.any { it.contains("24.86") || it.contains("67.00") })
        }
    }
}
