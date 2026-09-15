package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Availability and freshness are separate axes, and this fixes that separation in place.
 *
 * The point is representability: if these two concerns were ever collapsed into a single
 * enum, the combinations below would stop compiling. That would be a regression in what
 * Cirava is able to tell the truth about — most importantly `Available` data that is
 * simultaneously `Stale`, which a flattened model tends to render as simply "live".
 */
class LocationStateCombinationTest {

    private val policy = FreshnessPolicy.InitialDefaults

    private fun fix(
        age: Duration,
        precision: LocationPrecision = LocationPrecision.Precise,
        source: LocationSource = LocationSource.Fused
    ) = LocationFix(
        latitude = 24.8607,
        longitude = 67.0011,
        accuracyMeters = 12f,
        recordedAt = Instant.EPOCH.plusSeconds(age.inWholeSeconds),
        source = source,
        precision = precision
    )

    @Test
    fun `Available plus Recent is representable`() {
        val availability: LocationAvailability =
            LocationAvailability.Available(fix(age = 2.minutes))
        val freshness = policy.classify(2.minutes)

        val fix = (availability as LocationAvailability.Available).fix
        assertEquals(LocationPrecision.Precise, fix.precision)
        assertEquals(LocationFreshness.Recent, freshness)
    }

    @Test
    fun `Available plus Stale is representable and must not read as current`() {
        val availability: LocationAvailability =
            LocationAvailability.Available(fix(age = 3.hours))
        val freshness = policy.classify(3.hours)

        // A position we hold, that we must not present as current. The whole reason the
        // axes are separate: the fix is genuinely available *and* genuinely stale.
        assertNotNull((availability as LocationAvailability.Available).fix)
        assertEquals(LocationFreshness.Stale, freshness)
    }

    @Test
    fun `Offline carries a last-known fix whose freshness is still classifiable`() {
        val availability = LocationAvailability.Offline(lastKnown = fix(age = 45.minutes))
        val freshness = policy.classify(45.minutes)

        assertNotNull((availability as LocationAvailability.Offline).lastKnown)
        assertEquals(LocationFreshness.Stale, freshness)
    }

    @Test
    fun `Offline with no last-known fix is distinct from Offline with one`() {
        val never = LocationAvailability.Offline(lastKnown = null)
        assertNull(never.lastKnown)
    }

    @Test
    fun `NotShared is a standalone choice carrying no position`() {
        val availability: LocationAvailability = LocationAvailability.NotShared

        // Deliberately holds no fix and no freshness: there is nothing to be stale.
        // Rendering this as an error would misrepresent a person's decision.
        assertTrue(availability is LocationAvailability.NotShared)
    }

    @Test
    fun `PermissionRestricted distinguishes each restriction for remediation`() {
        val restrictions = LocationRestriction.entries.map {
            LocationAvailability.PermissionRestricted(it)
        }

        assertEquals(LocationRestriction.entries.size, restrictions.map { it.restriction }.toSet().size)
    }

    @Test
    fun `Approximate precision is independent of freshness`() {
        // Zone-level sharing is a user choice, so it can be perfectly fresh.
        val availability = LocationAvailability.Available(
            fix(age = 5.seconds, precision = LocationPrecision.Approximate)
        )
        val freshness = policy.classify(5.seconds)

        assertEquals(
            LocationPrecision.Approximate,
            (availability as LocationAvailability.Available).fix.precision
        )
        assertEquals(LocationFreshness.Live, freshness)
    }

    @Test
    fun `NeverAvailable is distinct from Offline without last-known`() {
        val never: LocationAvailability = LocationAvailability.NeverAvailable
        val offlineNoFix: LocationAvailability = LocationAvailability.Offline(lastKnown = null)

        // "We have never had a position" and "their device is unreachable right now"
        // require different copy and different user guidance.
        assertTrue(never != offlineNoFix)
    }
}
