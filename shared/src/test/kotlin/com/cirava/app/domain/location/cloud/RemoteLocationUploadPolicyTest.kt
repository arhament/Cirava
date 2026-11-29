package com.cirava.app.domain.location.cloud

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.SamplingQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.minutes

/**
 * Pins the shape of the upload and power policies (docs/adr/0041): time and distance
 * read together per movement class, staleness always wins, safety is never slowed,
 * approximate never asks for a fast cadence, and offline never publishes. The
 * numbers are initial defaults; the invariants are not.
 */
class RemoteLocationUploadPolicyTest {
    private val t0 = Instant.parse("2026-09-20T10:00:00Z")
    private val home = Coordinate(31.5204, 74.3587)
    private val policy = RemoteLocationUploadPolicy.InitialDefaults
    private val calm = UploadSituation(LocationPrecision.Precise, powerSaveMode = false, battery = BatteryBand.Normal, safetyActive = false, drivingActive = false, foreground = true, networkAvailable = true)

    private fun sample(at: Instant, coordinate: Coordinate = home, accuracy: Float? = 12f, speed: Float? = null) =
        LocationSample(coordinate, at, at.plusMillis(200), accuracy, null, speed, null, LocationSource.Gnss, LocationAccuracyMode.Precise)

    private fun metersNorth(from: Coordinate, meters: Double) = Coordinate(from.latitude + meters / 111_320.0, from.longitude)

    @Test
    fun `the first point is published unless it is worthless`() {
        assertEquals(UploadDecision.Publish(MovementClass.Stationary), policy.decide(sample(t0), null, calm, t0))
        assertTrue(policy.decide(sample(t0, accuracy = 5_000f), null, calm, t0) is UploadDecision.Skip)
    }

    @Test
    fun `stationary needs both time and distance, and staleness overrides both`() {
        val last = PublishedPoint(home, t0, 12f)
        assertEquals(SkipReason.TooSoon, (policy.decide(sample(t0.plusSeconds(60), metersNorth(home, 20.0)), last, calm, t0) as UploadDecision.Skip).reason)
        assertEquals(SkipReason.NotMaterial, (policy.decide(sample(t0.plusSeconds(400), metersNorth(home, 10.0)), last, calm, t0) as UploadDecision.Skip).reason)
        assertTrue(policy.decide(sample(t0.plusSeconds(400), metersNorth(home, 60.0)), last, calm, t0) is UploadDecision.Publish)
        // Ten minutes later a point ten metres away is still sent: the viewer's "updated X ago" must not drift unbounded.
        assertTrue(policy.decide(sample(t0.plusSeconds(601), metersNorth(home, 10.0)), last, calm, t0) is UploadDecision.Publish)
    }

    @Test
    fun `movement is classified from speed, then from displacement over time`() {
        assertEquals(MovementClass.Driving, MovementClassifier.classify(sample(t0, speed = 20f), null))
        assertEquals(MovementClass.Walking, MovementClassifier.classify(sample(t0, speed = 1.4f), null))
        assertEquals(MovementClass.Stationary, MovementClassifier.classify(sample(t0), null))
        val last = PublishedPoint(home, t0, 12f)
        assertEquals(MovementClass.Driving, MovementClassifier.classify(sample(t0.plusSeconds(10), metersNorth(home, 150.0)), last))
        assertEquals(MovementClass.Walking, MovementClassifier.classify(sample(t0.plusSeconds(30), metersNorth(home, 40.0)), last))
    }

    @Test
    fun `driving publishes far more often than standing still, and safety more often than anything`() {
        val last = PublishedPoint(home, t0, 12f)
        val driving = sample(t0.plusSeconds(12), metersNorth(home, 150.0), speed = 20f)
        assertTrue(policy.decide(driving, last, calm, t0) is UploadDecision.Publish)
        val crawl = sample(t0.plusSeconds(12), metersNorth(home, 3.0), speed = 0.1f)
        assertTrue(policy.decide(crawl, last, calm, t0) is UploadDecision.Skip)
        assertTrue(policy.decide(crawl, last, calm.copy(safetyActive = true), t0) is UploadDecision.Publish)
        // Safety ignores every power stretch.
        val cadence = policy.cadenceFor(MovementClass.Stationary, calm.copy(safetyActive = true, powerSaveMode = true, battery = BatteryBand.Critical))
        assertEquals(policy.responsive, cadence)
    }

    @Test
    fun `power save and low battery only ever stretch, approximate never goes fast, offline never publishes`() {
        val base = policy.cadenceFor(MovementClass.Walking, calm)
        assertTrue(policy.cadenceFor(MovementClass.Walking, calm.copy(powerSaveMode = true)).minInterval > base.minInterval)
        assertTrue(policy.cadenceFor(MovementClass.Walking, calm.copy(battery = BatteryBand.Critical)).minInterval > policy.cadenceFor(MovementClass.Walking, calm.copy(battery = BatteryBand.Low)).minInterval)
        assertTrue(policy.cadenceFor(MovementClass.Driving, calm.copy(sharingPrecision = LocationPrecision.Approximate)).minInterval >= policy.approximateMinInterval)
        assertEquals(SkipReason.Offline, (policy.decide(sample(t0.plusSeconds(700), metersNorth(home, 500.0)), PublishedPoint(home, t0, 12f), calm.copy(networkAvailable = false), t0) as UploadDecision.Skip).reason)
    }

    @Test
    fun `a poor fix waits for a better one until the last point goes stale, and an older capture is never resent`() {
        val last = PublishedPoint(home, t0, 12f)
        assertEquals(SkipReason.PoorAccuracy, (policy.decide(sample(t0.plusSeconds(120), metersNorth(home, 300.0), accuracy = 900f), last, calm, t0) as UploadDecision.Skip).reason)
        assertTrue(policy.decide(sample(t0.plusSeconds(700), metersNorth(home, 300.0), accuracy = 900f), last, calm, t0) is UploadDecision.Publish)
        assertEquals(SkipReason.NotNewer, (policy.decide(sample(t0.minusSeconds(1), metersNorth(home, 300.0)), last, calm, t0) as UploadDecision.Skip).reason)
    }

    @Test
    fun `coalescing keeps the newer fix unless it is much worse than one taken moments before`() {
        val good = sample(t0, accuracy = 8f)
        val worse = sample(t0.plusSeconds(5), metersNorth(home, 5.0), accuracy = 50f)
        val later = sample(t0.plusSeconds(90), metersNorth(home, 5.0), accuracy = 50f)
        assertEquals(good, policy.betterOf(good, worse))
        assertEquals(later, policy.betterOf(good, later))
        // Order of arguments never matters.
        assertEquals(policy.betterOf(good, worse), policy.betterOf(worse, good))
    }

    @Test
    fun `the power policy plans continuous sharing by movement and battery, and never high accuracy when stretched`() {
        val power = LocationPowerPolicy.InitialDefaults
        assertEquals(power.stationary, power.plan(CollectionMode.ContinuousSharing, LocationAccuracyMode.Precise, MovementClass.Stationary, calm))
        assertEquals(power.driving, power.plan(CollectionMode.ContinuousSharing, LocationAccuracyMode.Precise, MovementClass.Driving, calm))
        assertEquals(power.safety, power.plan(CollectionMode.ContinuousSharing, LocationAccuracyMode.Precise, MovementClass.Stationary, calm.copy(safetyActive = true, battery = BatteryBand.Critical)))
        assertEquals(power.approximate, power.plan(CollectionMode.ContinuousSharing, LocationAccuracyMode.Approximate, MovementClass.Driving, calm))
        val stretched = power.plan(CollectionMode.ContinuousSharing, LocationAccuracyMode.Precise, MovementClass.Driving, calm.copy(powerSaveMode = true))!!
        assertEquals(SamplingQuality.BalancedPower, stretched.quality)
        assertEquals(power.driving.interval * 2, stretched.interval)
        assertNull(power.plan(CollectionMode.Idle, LocationAccuracyMode.Precise, MovementClass.Stationary, calm))
        assertEquals(power.foreground.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, false), power.plan(CollectionMode.ForegroundUse, LocationAccuracyMode.Precise, MovementClass.Driving, calm))
    }

    @Test
    fun `publication rules refuse the future, the distant past and impossible numbers`() {
        val now = t0
        assertNull(LocationPublicationRules.validate(now.minusSeconds(5), 12f, 3f, 90f, now))
        assertEquals(LocationPublicationRules.Rejection.FutureCapture, LocationPublicationRules.validate(now.plusSeconds(61), 12f, null, null, now))
        assertNull(LocationPublicationRules.validate(now.plusSeconds(59), 12f, null, null, now))
        assertEquals(LocationPublicationRules.Rejection.TooOld, LocationPublicationRules.validate(now.minusSeconds(24 * 3600 + 1), 12f, null, null, now))
        assertEquals(LocationPublicationRules.Rejection.AccuracyOutOfRange, LocationPublicationRules.validate(now, 20_000f, null, null, now))
        assertEquals(LocationPublicationRules.Rejection.SpeedOutOfRange, LocationPublicationRules.validate(now, 12f, 300f, null, now))
        assertEquals(LocationPublicationRules.Rejection.BearingOutOfRange, LocationPublicationRules.validate(now, 12f, null, 360f, now))
    }

    @Test
    fun `a remote location is accepted only when newer, and its freshness is measured from capture`() {
        fun remote(captured: Instant, seq: Long) = RemoteLocation(AccountId("a"), home, captured, captured.plusSeconds(1), 10f, LocationPrecision.Precise, LocationSource.Unknown, false, null, null, seq)
        val first = remote(t0, 1)
        assertTrue(first.isNewerThan(null))
        assertTrue(remote(t0.plusSeconds(1), 2).isNewerThan(first))
        assertTrue(remote(t0, 2).isNewerThan(first))
        assertFalse(remote(t0, 1).isNewerThan(first))
        assertFalse(remote(t0.minusSeconds(1), 9).isNewerThan(first))
        assertEquals(LocationFreshness.Live, first.freshness(t0.plusSeconds(20)))
        assertEquals(LocationFreshness.Stale, first.freshness(t0.plus(31.minutes.inWholeSeconds, java.time.temporal.ChronoUnit.SECONDS)))
        assertEquals(kotlin.time.Duration.ZERO, remote(t0.plusSeconds(5), 1).age(t0))
    }

    @Test
    fun `a sharer who stands still keeps receiving fixes, so the people watching never see them go stale`() {
        // 2026-11-29: a 25 m platform floor gave a phone on a desk no fix for 66 minutes, its sharing service running.
        val power = LocationPowerPolicy.InitialDefaults
        val upload = RemoteLocationUploadPolicy()
        for (plan in listOf(power.stationary, power.walking, power.driving, power.safety, power.approximate)) {
            assertTrue("no continuous plan may drop fixes by distance: $plan", plan.minDisplacementMeters == 0f)
        }
        // Often enough that a still phone's next point reaches the server well inside "Aging" (30 min) after staleness.
        assertTrue(power.stationary.interval <= upload.maxStaleness)
        // Street level, not city level: the next point of a precise sharer at home is still a precise one.
        assertEquals(SamplingQuality.BalancedPower, power.stationary.quality)
        // And a still phone is still thinned to one point per maxStaleness.
        val last = PublishedPoint(home, t0, 20f)
        assertTrue(upload.decide(sample(t0.plusSeconds(120), accuracy = 30f), last, calm, t0.plusSeconds(120)) is UploadDecision.Skip)
        assertTrue(upload.decide(sample(t0.plusSeconds(600), accuracy = 30f), last, calm, t0.plusSeconds(600)) is UploadDecision.Publish)
    }
}
