package com.cirava.app.domain.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The derivation table. What blocks what, what a last-known position looks like, and
 * the one property the whole phase exists for: a stale position is never Live.
 */
class LocationTruthTest {

    private val now = Instant.parse("2026-09-16T10:00:00Z")
    private val policy = FreshnessPolicy.InitialDefaults

    private fun sample(ageSeconds: Long, mocked: Boolean = false, skew: Boolean = false) = LocationSample(
        coordinate = Coordinate(24.8607, 67.0011),
        capturedAt = now.minusSeconds(ageSeconds),
        receivedAt = now.minusSeconds(ageSeconds),
        accuracyMeters = 20f, altitudeMeters = null, speedMps = null, bearingDegrees = null,
        source = LocationSource.Unknown, accuracyMode = LocationAccuracyMode.Precise,
        mocked = mocked, clockSkewSuspected = skew
    )

    private fun system(
        permission: LocationPermissionStatus = LocationPermissionStatus.Precise,
        services: Boolean = true,
        restricted: Boolean = false,
        powerSave: Boolean = false
    ) = LocationSystemStatus(permission, services, restricted, powerSave)

    private fun state(
        mode: CollectionMode = CollectionMode.ForegroundUse,
        system: LocationSystemStatus = system(),
        phase: EnginePhase = EnginePhase.Idle,
        latest: LocationSample? = null,
        lastKnown: Boolean = false
    ) = OwnLocationState(mode, system, phase, latest, lastKnown, LocationTelemetry.Snapshot.Empty)

    private fun derive(state: OwnLocationState, need: PermissionNeed = PermissionNeed.CanAsk) =
        LocationTruth.derive(state, now, policy, need)

    // ---- precedence -----------------------------------------------------------------

    @Test
    fun `no permission blocks everything, even a running engine with a sample`() {
        val truth = derive(state(system = system(permission = LocationPermissionStatus.NotGranted), phase = EnginePhase.Running, latest = sample(1)))
        assertEquals(LocationTruth.PermissionRequired(PermissionNeed.CanAsk, emptySet()), truth)
    }

    @Test
    fun `permanent denial is carried so the UI never offers a dialog that cannot appear`() {
        val truth = derive(state(system = system(permission = LocationPermissionStatus.NotGranted)), PermissionNeed.DeniedPermanently)
        assertEquals(PermissionNeed.DeniedPermanently, (truth as LocationTruth.PermissionRequired).need)
    }

    @Test
    fun `services off beats the engine phase but not the permission`() {
        assertTrue(derive(state(system = system(services = false), phase = EnginePhase.Running, latest = sample(1))) is LocationTruth.ServicesDisabled)
        assertTrue(derive(state(system = system(permission = LocationPermissionStatus.NotGranted, services = false))) is LocationTruth.PermissionRequired)
    }

    // ---- phases ---------------------------------------------------------------------

    @Test
    fun `idle with nothing is Idle with no last-known`() {
        val truth = derive(state()) as LocationTruth.Idle
        assertNull(truth.lastKnown)
        assertNull(truth.lastKnownFreshness)
    }

    @Test
    fun `idle with a cached position carries it as last-known with its real age`() {
        val truth = derive(state(latest = sample(45 * 60), lastKnown = true)) as LocationTruth.Idle
        assertEquals(LocationFreshness.Stale, truth.lastKnownFreshness)
    }

    @Test
    fun `acquiring with a last-known shows it, running without a sample is still acquiring`() {
        assertTrue((derive(state(phase = EnginePhase.Acquiring, latest = sample(60), lastKnown = true)) as LocationTruth.Acquiring).lastKnown != null)
        assertTrue(derive(state(phase = EnginePhase.Running, latest = null)) is LocationTruth.Acquiring)
    }

    @Test
    fun `running with a fresh sample is Positioned and Live`() {
        val truth = derive(state(phase = EnginePhase.Running, latest = sample(3))) as LocationTruth.Positioned
        assertEquals(LocationFreshness.Live, truth.freshness)
        assertFalse(truth.isLastKnown)
    }

    @Test
    fun `a stale position is never Live, even while the engine is running`() {
        val truth = derive(state(phase = EnginePhase.Running, latest = sample(2 * 3600))) as LocationTruth.Positioned
        assertEquals(LocationFreshness.Stale, truth.freshness)
    }

    @Test
    fun `freshness ages with the clock and no new sample`() {
        val s = state(phase = EnginePhase.Running, latest = sample(0))
        assertEquals(LocationFreshness.Live, (LocationTruth.derive(s, now, policy, PermissionNeed.CanAsk) as LocationTruth.Positioned).freshness)
        assertEquals(LocationFreshness.Recent, (LocationTruth.derive(s, now.plusSeconds(120), policy, PermissionNeed.CanAsk) as LocationTruth.Positioned).freshness)
        assertEquals(LocationFreshness.Stale, (LocationTruth.derive(s, now.plusSeconds(2.hours.inWholeSeconds), policy, PermissionNeed.CanAsk) as LocationTruth.Positioned).freshness)
    }

    @Test
    fun `a running engine that has only a cached position marks it last-known`() {
        val truth = derive(state(phase = EnginePhase.Running, latest = sample(10), lastKnown = true)) as LocationTruth.Positioned
        assertTrue(truth.isLastKnown)
    }

    @Test
    fun `provider unavailable and failure keep the last-known and say why`() {
        val unavailable = derive(state(phase = EnginePhase.ProviderUnavailable, latest = sample(10), lastKnown = true)) as LocationTruth.ProviderUnavailable
        assertTrue(unavailable.lastKnown != null)
        val failed = derive(state(phase = EnginePhase.Failed("IllegalArgumentException"))) as LocationTruth.Failed
        assertEquals("IllegalArgumentException", failed.cause)
    }

    // ---- caveats --------------------------------------------------------------------

    @Test
    fun `caveats are attached, never substituted for the truth`() {
        val truth = derive(
            state(system = system(restricted = true, powerSave = true), phase = EnginePhase.Running, latest = sample(1, mocked = true, skew = true))
        )
        assertTrue(truth is LocationTruth.Positioned)
        assertEquals(LocationCaveat.entries.toSet(), truth.caveats)
    }

    @Test
    fun `derivation is deterministic`() {
        val s = state(phase = EnginePhase.Running, latest = sample(7))
        assertEquals(derive(s), derive(s))
    }

    @Test
    fun `a last-known flag without a sample is impossible`() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            state(latest = null, lastKnown = true)
        }
        assertEquals(1.seconds, sample(1).age(now))
    }
}
