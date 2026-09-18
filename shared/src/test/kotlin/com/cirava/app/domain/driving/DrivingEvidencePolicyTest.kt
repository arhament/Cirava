package com.cirava.app.domain.driving

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationFreshness
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * The deterministic read of movement evidence (docs/adr/0023): every combination the
 * review asked for, with the thresholds exercised exactly at their edges. Coordinates
 * are a public landmark, never a real position.
 */
class DrivingEvidencePolicyTest {

    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val landmark = Coordinate(48.8584, 2.2945)
    private val freshness = FreshnessPolicy.InitialDefaults
    private val movement = MovementPolicy.InitialDefaults
    private val policy = DrivingEvidencePolicy.InitialDefaults

    private fun sample(
        ageSeconds: Long = 0,
        speed: Float? = 0f,
        mode: LocationAccuracyMode = LocationAccuracyMode.Precise,
        mocked: Boolean = false
    ) = LocationSample(landmark, now.minusSeconds(ageSeconds), now.minusSeconds(ageSeconds), 10f, null, speed, null, LocationSource.Gnss, mode, mocked)

    private fun evidence(ageSeconds: Long = 0, speed: Float? = 0f, mode: LocationAccuracyMode = LocationAccuracyMode.Precise, mocked: Boolean = false) =
        DrivingEvidence.from(sample(ageSeconds, speed, mode, mocked), movement)

    /** A run of Elevated precise samples every 5 s ending now, spanning [seconds]. */
    private fun elevatedRun(seconds: Long, speed: Float = 12f): List<DrivingEvidence> =
        (0..(seconds / 5)).map { i -> evidence(ageSeconds = seconds - i * 5, speed = speed) }

    private val session = DrivingSession(DrivingSessionId("d1"), AccountId("acct_me"), DrivingStartMode.UserStarted, now.minusSeconds(600))

    // ---- movement buckets --------------------------------------------------------------------

    @Test
    fun `movement buckets are inclusive at the lower bound and exclusive at the upper`() {
        assertEquals(MovementLevel.Stationary, movement.classify(0f))
        assertEquals(MovementLevel.Stationary, movement.classify(0.49f))
        assertEquals(MovementLevel.Low, movement.classify(0.5f))
        assertEquals(MovementLevel.Low, movement.classify(2.99f))
        assertEquals(MovementLevel.Sustained, movement.classify(3f))
        assertEquals(MovementLevel.Sustained, movement.classify(7.99f))
        assertEquals(MovementLevel.Elevated, movement.classify(8f))
        assertEquals(MovementLevel.Elevated, movement.classify(40f))
        assertThrows(IllegalArgumentException::class.java) { MovementPolicy(stationaryBelow = 3f, lowBelow = 2f) }
    }

    // ---- what a sample can support -----------------------------------------------------------

    @Test
    fun `only a live, precise, unmocked sample with a speed can support a current-state claim`() {
        assertTrue(evidence().usableForCurrentState(now, freshness))
        assertFalse(evidence(ageSeconds = 31).usableForCurrentState(now, freshness))
        assertTrue(evidence(ageSeconds = 30).usableForCurrentState(now, freshness))
        assertFalse(evidence(mode = LocationAccuracyMode.Approximate).usableForCurrentState(now, freshness))
        assertFalse(evidence(mocked = true).usableForCurrentState(now, freshness))
        assertFalse(evidence(speed = null).usableForCurrentState(now, freshness))
        assertEquals(LocationFreshness.Stale, evidence(ageSeconds = 3600).freshnessAt(now, freshness))
        // The same sample goes stale as the clock moves: freshness is never stored.
        val e = evidence()
        assertTrue(e.usableForCurrentState(now, freshness))
        assertFalse(e.usableForCurrentState(now.plusSeconds(31), freshness))
    }

    // ---- the policy, case by case ------------------------------------------------------------

    @Test
    fun `no signals is Unknown`() {
        val a = policy.assess(null, emptyList(), now)
        assertEquals(DrivingConfidence.Unknown, a.confidence)
        assertEquals(listOf(EvidenceReason.NoEvidence), a.reasons)
    }

    @Test
    fun `high speed with a stale location is Unknown, never driving`() {
        val a = policy.assess(null, listOf(evidence(ageSeconds = 31, speed = 30f)), now)
        assertEquals(DrivingConfidence.Unknown, a.confidence)
        assertEquals(listOf(EvidenceReason.StaleEvidence), a.reasons)
        // A whole stale history at high speed changes nothing.
        val stale = (0..20).map { evidence(ageSeconds = 120 + it * 5L, speed = 30f) }
        assertEquals(DrivingConfidence.Unknown, policy.assess(null, stale, now).confidence)
    }

    @Test
    fun `a mocked location is Unknown even at high speed and fresh`() {
        val a = policy.assess(null, listOf(evidence(speed = 30f, mocked = true)), now)
        assertEquals(DrivingConfidence.Unknown, a.confidence)
        assertEquals(listOf(EvidenceReason.MockedLocation), a.reasons)
    }

    @Test
    fun `a sample without speed is Unknown`() {
        val a = policy.assess(null, listOf(evidence(speed = null)), now)
        assertEquals(DrivingConfidence.Unknown, a.confidence)
        assertEquals(listOf(EvidenceReason.NoSpeedInSample), a.reasons)
    }

    @Test
    fun `approximate location is at most PossibleDriving, and Unknown when not moving`() {
        val moving = policy.assess(null, elevatedRun(120).map { it.copy(accuracyMode = LocationAccuracyMode.Approximate) }, now)
        assertEquals(DrivingConfidence.PossibleDriving, moving.confidence)
        assertEquals(listOf(EvidenceReason.ApproximateLocation, EvidenceReason.ElevatedTooBrief), moving.reasons)
        val still = policy.assess(null, listOf(evidence(speed = 0f, mode = LocationAccuracyMode.Approximate)), now)
        assertEquals(DrivingConfidence.Unknown, still.confidence)
        assertEquals(listOf(EvidenceReason.ApproximateLocation, EvidenceReason.Stationary), still.reasons)
    }

    @Test
    fun `fresh precise stationary or walking pace is NotDriving`() {
        assertEquals(DrivingConfidence.NotDriving, policy.assess(null, listOf(evidence(speed = 0f)), now).confidence)
        val walking = policy.assess(null, listOf(evidence(speed = 1.4f)), now)
        assertEquals(DrivingConfidence.NotDriving, walking.confidence)
        assertEquals(listOf(EvidenceReason.LowMovement), walking.reasons)
    }

    @Test
    fun `sustained movement is PossibleDriving`() {
        val a = policy.assess(null, listOf(evidence(speed = 5f)), now)
        assertEquals(DrivingConfidence.PossibleDriving, a.confidence)
        assertEquals(listOf(EvidenceReason.SustainedMovement), a.reasons)
    }

    @Test
    fun `elevated movement is PossibleDriving until a full minute, then LikelyDriving - exactly at the boundary`() {
        val brief = policy.assess(null, elevatedRun(55), now)
        assertEquals(DrivingConfidence.PossibleDriving, brief.confidence)
        assertEquals(listOf(EvidenceReason.ElevatedTooBrief), brief.reasons)
        assertEquals(Duration.ofSeconds(55), brief.elevatedFor)

        val exact = policy.assess(null, elevatedRun(60), now)
        assertEquals(DrivingConfidence.LikelyDriving, exact.confidence)
        assertEquals(listOf(EvidenceReason.ElevatedSustained), exact.reasons)
        assertEquals(Duration.ofSeconds(60), exact.elevatedFor)

        assertEquals(DrivingConfidence.LikelyDriving, policy.assess(null, elevatedRun(300), now).confidence)
    }

    @Test
    fun `a gap longer than maxGap, or a non-elevated sample, breaks the run`() {
        // 30 s of Elevated, a 25 s gap, then 40 s of Elevated: only the trailing 40 s count.
        val early = (0..6).map { i -> evidence(ageSeconds = 95 - i * 5L, speed = 12f) }
        val late = (0..8).map { i -> evidence(ageSeconds = 40 - i * 5L, speed = 12f) }
        val a = policy.assess(null, early + late, now)
        assertEquals(DrivingConfidence.PossibleDriving, a.confidence)
        assertEquals(Duration.ofSeconds(40), a.elevatedFor)

        // A stationary sample in the middle of a long run also breaks it.
        val broken = elevatedRun(120).map { if (it.capturedAt == now.minusSeconds(30)) it.copy(speedMps = 0f, level = MovementLevel.Stationary) else it }
        assertEquals(DrivingConfidence.PossibleDriving, policy.assess(null, broken, now).confidence)
        assertEquals(Duration.ofSeconds(25), policy.assess(null, broken, now).elevatedFor)
    }

    @Test
    fun `conflicting signals - the latest sample decides what can be claimed now`() {
        val history = elevatedRun(120).dropLast(1) + evidence(speed = 0f)
        val a = policy.assess(null, history, now)
        assertEquals(DrivingConfidence.NotDriving, a.confidence)
        // And the same live history, assessed a minute later, is Unknown: nothing about it is current any more.
        assertEquals(DrivingConfidence.Unknown, policy.assess(null, elevatedRun(120), now.plusSeconds(60)).confidence)
        assertEquals(listOf(EvidenceReason.StaleEvidence), policy.assess(null, elevatedRun(120), now.plusSeconds(60)).reasons)
    }

    @Test
    fun `a user-started session is reported as UserStarted with the evidence reasons attached, never upgraded by them`() {
        val none = policy.assess(session, emptyList(), now)
        assertEquals(DrivingConfidence.UserStarted, none.confidence)
        assertEquals(listOf(EvidenceReason.UserStartedSession, EvidenceReason.NoEvidence), none.reasons)

        val moving = policy.assess(session, elevatedRun(120), now)
        assertEquals(DrivingConfidence.UserStarted, moving.confidence)
        assertEquals(listOf(EvidenceReason.UserStartedSession, EvidenceReason.ElevatedSustained), moving.reasons)
        assertEquals(Duration.ofSeconds(120), moving.elevatedFor)

        // An ended session is not "user started" any more: the passive read stands alone.
        val ended = session.copy(state = DrivingSessionState.Completed, endedAt = now.minusSeconds(1))
        assertEquals(DrivingConfidence.LikelyDriving, policy.assess(ended, elevatedRun(120), now).confidence)
    }

    @Test
    fun `same evidence, same answer`() {
        val window = elevatedRun(90)
        assertEquals(policy.assess(session, window, now), policy.assess(session, window.shuffled(), now))
        assertEquals(policy.assess(null, window, now), policy.assess(null, window, now))
    }

    @Test
    fun `thresholds are parameters - a stricter policy needs a longer run`() {
        val strict = DrivingEvidencePolicy(freshness, likelyAfter = Duration.ofSeconds(180), maxGap = Duration.ofSeconds(6))
        assertEquals(DrivingConfidence.PossibleDriving, strict.assess(null, elevatedRun(120), now).confidence)
        assertEquals(DrivingConfidence.LikelyDriving, strict.assess(null, elevatedRun(180), now).confidence)
        // The run's 5 s spacing is inside a 6 s maxGap, but not inside 4 s.
        assertEquals(Duration.ZERO, DrivingEvidencePolicy(freshness, maxGap = Duration.ofSeconds(4)).assess(null, elevatedRun(180), now).elevatedFor)
    }
}
