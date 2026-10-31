package com.cirava.app.domain.driving

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationSample
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.LocationTelemetry
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.permission.Basis
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.testing.FakeInteractionSource
import com.cirava.app.testing.MemoryDrivingRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The service over the real circle services, a fake location engine and a fake
 * interaction source: what each call records, that observation is attached exactly
 * while a session is active and detached after, that abandonment is found once, and
 * that sharing is consent the evaluator checks (docs/adr/0023–0026).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DrivingServiceTest {

    private val start = Instant.parse("2026-09-17T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val ali = AccountId("acct_ali")
    private val landmark = Coordinate(51.5007, -0.1246)

    private class FakeLocation : LocationRepository {
        val flow = MutableStateFlow(
            OwnLocationState(CollectionMode.Idle, LocationSystemStatus(LocationPermissionStatus.Precise, true, false, false), EnginePhase.Idle, null, false, LocationTelemetry.Snapshot.Empty)
        )
        override val state: StateFlow<OwnLocationState> = flow
        override fun setMode(mode: CollectionMode) { flow.value = flow.value.copy(mode = mode) }
        override fun refreshSystemStatus() {}
        fun fix(sample: LocationSample) { flow.value = flow.value.copy(phase = EnginePhase.Running, latest = sample, latestIsLastKnown = false) }
    }

    /** The server's side of driving presence, scripted. */
    private class RecordingPresence : com.cirava.app.domain.driving.DrivingPresenceGateway {
        var reachable = true
        val published = mutableListOf<Triple<com.cirava.app.domain.circle.CircleId?, Boolean, Instant?>>()
        override suspend fun publish(circleId: com.cirava.app.domain.circle.CircleId?, active: Boolean, since: Instant?): Boolean {
            if (!reachable) return false
            published += Triple(circleId, active, since); return true
        }
        override suspend fun circle(circleId: com.cirava.app.domain.circle.CircleId) = emptyList<com.cirava.app.domain.driving.MemberDriving>()
    }

    private inner class World(scope: CoroutineScope) {
        val presence = RecordingPresence()
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val driving = MemoryDrivingRepository()
        val location = FakeLocation()
        val interactions = FakeInteractionSource()
        val foreground = AppForegroundState()
        val service = DrivingService(
            driving, repo, location, interactions, foreground,
            FreshnessPolicy.InitialDefaults, MovementPolicy.InitialDefaults, DrivingEvidencePolicy.InitialDefaults, DrivingAbandonPolicy.InitialDefaults,
            clock, scope, java.util.Optional.of(presence)
        ).also { it.start() }

        suspend fun familyOwnedBy(owner: AccountId, others: List<AccountId> = emptyList()): Circle {
            val c = circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!
            others.forEach { who ->
                val inv = invitations.create(owner, c.id, recipient = who).getOrNull()!!
                assertTrue(invitations.accept(who, inv.token).isOk)
            }
            return c
        }

        val events get() = driving.appended
    }

    private fun world(block: suspend TestScope.(World) -> Unit) = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val w = World(scope)
        advanceUntilIdle()
        try { block(w) } finally { scope.cancel() }
    }

    private fun sample(ageSeconds: Long = 0, speed: Float? = 12f, mode: LocationAccuracyMode = LocationAccuracyMode.Precise, mocked: Boolean = false) =
        LocationSample(landmark, now.minusSeconds(ageSeconds), now.minusSeconds(ageSeconds), 8f, null, speed, null, LocationSource.Gnss, mode, mocked)

    // ---- presence across phones ---------------------------------------------------------------------

    @Test
    fun `the server is told the circle and whether they're driving, always the whole current state`() = world { w ->
        val family = w.familyOwnedBy(me, listOf(sara))
        assertTrue(w.service.share(me, family.id).isOk)
        assertEquals(true, w.service.publishPresence(me))
        assertEquals(Triple(family.id, false, null), w.presence.published.last())

        val s = w.service.startSession(me).getOrNull()!!
        assertEquals(true, w.service.publishPresence(me))
        assertEquals(Triple(family.id, true, s.startedAt), w.presence.published.last())

        w.service.endSession(me, s.id)
        assertTrue(w.service.stopSharing(me).isOk)
        assertEquals(true, w.service.publishPresence(me))
        assertEquals(Triple(null, false, null), w.presence.published.last())
    }

    @Test
    fun `an unreachable server is reported as not told, never as told`() = world { w ->
        val family = w.familyOwnedBy(me, listOf(sara))
        w.service.share(me, family.id)
        w.presence.reachable = false
        assertEquals(false, w.service.publishPresence(me))
        assertTrue(w.presence.published.isEmpty())
    }

    // ---- sessions ------------------------------------------------------------------------------

    @Test
    fun `start records a user-started session and an event, and only one may run`() = world { w ->
        val s = w.service.startSession(me).getOrNull()!!
        assertEquals(DrivingStartMode.UserStarted, s.startMode)
        assertEquals(DrivingSessionState.Active, s.state)
        assertEquals(listOf<DrivingEvent>(DrivingEvent.SessionStarted(me, start, s.id)), w.events)
        assertEquals(DrivingError.SessionAlreadyActive, w.service.startSession(me).errorOrNull())
        assertEquals(s, w.service.visibleTo(me).active)
        assertEquals(DrivingConfidence.UserStarted, w.service.visibleTo(me).assessment.confidence)
    }

    @Test
    fun `end completes the session, records the elapsed time, refuses a second end, and nobody else may end it`() = world { w ->
        val s = w.service.startSession(me).getOrNull()!!
        now = start.plusSeconds(2520)
        assertEquals(DrivingError.Denied(DenialReason.NotTheSubject), w.service.endSession(sara, s.id).errorOrNull())
        val ended = w.service.endSession(me, s.id).getOrNull()!!
        assertEquals(DrivingSessionState.Completed, ended.state)
        assertEquals(Duration.ofSeconds(2520), ended.elapsedAt(now.plusSeconds(999)))
        assertEquals(DrivingEvent.SessionEnded(me, now, s.id, DrivingSessionState.Completed), w.events.last())
        assertEquals(DrivingError.InvalidTransition(DrivingSessionState.Completed, DrivingSessionState.Completed), w.service.endSession(me, s.id).errorOrNull())
        assertEquals(DrivingError.SessionNotFound, w.service.endSession(me, DrivingSessionId("nope")).errorOrNull())
        assertNull(w.service.visibleTo(me).active)
        // The passive read stands on its own once the session is over.
        assertEquals(DrivingConfidence.Unknown, w.service.visibleTo(me).assessment.confidence)
    }

    @Test
    fun `a session nobody observed for two hours is abandoned once, on the next evaluation, with its end at the deadline`() = world { w ->
        val s = w.service.startSession(me).getOrNull()!!
        now = start.plus(Duration.ofHours(2)).minusMillis(1)
        w.service.evaluate()
        assertEquals(DrivingSessionState.Active, w.driving.get().sessions.single().state)
        now = start.plus(Duration.ofHours(5))
        assertNull(w.service.visibleTo(me).active)
        val abandoned = w.driving.get().sessions.single()
        assertEquals(DrivingSessionState.Abandoned, abandoned.state)
        assertEquals(start.plus(Duration.ofHours(2)), abandoned.endedAt)
        assertEquals(1, w.events.count { it is DrivingEvent.SessionEnded })
        w.service.evaluate()
        assertEquals(1, w.events.count { it is DrivingEvent.SessionEnded })
        assertEquals(DrivingError.InvalidTransition(DrivingSessionState.Abandoned, DrivingSessionState.Completed), w.service.endSession(me, s.id).errorOrNull())
        // And a new session can start.
        assertTrue(w.service.startSession(me).isOk)
    }

    // ---- evidence ------------------------------------------------------------------------------

    @Test
    fun `location fixes are read as evidence only while a session is active, summarised, and never stored as samples`() = world { w ->
        w.location.fix(sample(speed = 12f))
        advanceUntilIdle()
        assertTrue(w.service.window.value.isEmpty())

        val s = w.service.startSession(me).getOrNull()!!
        advanceUntilIdle()
        // The observer sees the current fix first, then each new one.
        (1..12).forEach { i -> now = start.plusSeconds(i * 5L); w.location.fix(sample(speed = 12f)); advanceUntilIdle() }
        val view = w.service.visibleTo(me)
        assertEquals(DrivingConfidence.UserStarted, view.assessment.confidence)
        assertTrue(view.assessment.reasons.contains(EvidenceReason.ElevatedSustained))
        val summary = w.driving.get().sessions.single().evidence
        assertEquals(13, summary.sampleCount)
        assertEquals(MovementLevel.Elevated, summary.peakMovement)
        assertEquals(60L, summary.movingSeconds)
        assertEquals(now, summary.lastEvidenceAt)
        assertEquals(13, w.service.window.value.size)

        // Ending detaches: the window is cleared and later fixes are ignored.
        w.service.endSession(me, s.id)
        advanceUntilIdle()
        assertTrue(w.service.window.value.isEmpty())
        now = now.plusSeconds(5); w.location.fix(sample(speed = 12f)); advanceUntilIdle()
        assertEquals(13, w.driving.get().sessions.single().evidence.sampleCount)
    }

    @Test
    fun `stale, mocked and approximate fixes are counted but never become usable evidence or a stronger claim`() = world { w ->
        val s = w.service.startSession(me).getOrNull()!!
        w.service.recordSample(sample(ageSeconds = 120, speed = 30f))
        w.service.recordSample(sample(speed = 30f, mocked = true))
        w.service.recordSample(sample(speed = 30f, mode = LocationAccuracyMode.Approximate))
        // The live read carries every sample; the store is written on the flush cadence and at the end.
        val summary = w.service.visibleTo(me).active!!.evidence
        assertEquals(3, summary.sampleCount)
        assertEquals(0, summary.usableSampleCount)
        assertNull(summary.peakMovement)
        assertEquals(0L, summary.movingSeconds)
        val a = w.service.visibleTo(me).assessment
        assertEquals(DrivingConfidence.UserStarted, a.confidence)
        assertTrue(a.reasons.contains(EvidenceReason.ApproximateLocation))
        w.service.endSession(me, s.id)
        assertEquals(summary, w.driving.get().sessions.single().evidence)
    }

    @Test
    fun `the evidence summary is written at most every thirty seconds, on leaving the app, and in the same write as the end`() = world { w ->
        val s = w.service.startSession(me).getOrNull()!!
        advanceUntilIdle()
        val afterStart = w.driving.writes
        // First fix: written at once (nothing was flushed yet). The next five, inside thirty seconds, are held.
        w.service.recordSample(sample(speed = 12f))
        assertEquals(afterStart + 1, w.driving.writes)
        (1..5).forEach { i -> now = start.plusSeconds(i * 5L); w.service.recordSample(sample(speed = 12f)) }
        assertEquals(afterStart + 1, w.driving.writes)
        assertEquals(1, w.driving.get().sessions.single().evidence.sampleCount)
        assertEquals(6, w.service.visibleTo(me).active!!.evidence.sampleCount)
        // Thirty seconds after the last write, the next fix flushes.
        now = start.plusSeconds(30); w.service.recordSample(sample(speed = 12f))
        assertEquals(afterStart + 2, w.driving.writes)
        assertEquals(7, w.driving.get().sessions.single().evidence.sampleCount)
        // Leaving the app writes what is pending immediately.
        now = start.plusSeconds(35); w.service.recordSample(sample(speed = 12f))
        assertEquals(afterStart + 2, w.driving.writes)
        w.foreground.set(true); advanceUntilIdle() // coming to the front is an interaction write of its own
        val beforeLeaving = w.driving.writes
        w.foreground.set(false); advanceUntilIdle()
        assertEquals(beforeLeaving + 1, w.driving.writes)
        assertEquals(8, w.driving.get().sessions.single().evidence.sampleCount)
        // A write that fails keeps the summary pending; nothing is lost.
        now = start.plusSeconds(70); w.driving.failNextWrites = 1; w.service.recordSample(sample(speed = 12f))
        assertEquals(8, w.driving.get().sessions.single().evidence.sampleCount)
        assertEquals(9, w.service.visibleTo(me).active!!.evidence.sampleCount)
        // The end carries the pending summary in its own write.
        now = start.plusSeconds(75)
        val beforeEnd = w.driving.writes
        val ended = w.service.endSession(me, s.id).getOrNull()!!
        assertEquals(9, ended.evidence.sampleCount)
        assertEquals(9, w.driving.get().sessions.single().evidence.sampleCount)
        assertEquals(beforeEnd + 1, w.driving.writes)
    }

    @Test
    fun `a session started inside the previous flush interval still writes its first fix at once`() = world { w ->
        val first = w.service.startSession(me).getOrNull()!!
        w.service.recordSample(sample(speed = 12f))
        now = start.plusSeconds(10)
        w.service.endSession(me, first.id)
        advanceUntilIdle()
        now = start.plusSeconds(15)
        w.service.startSession(me)
        val before = w.driving.writes
        w.service.recordSample(sample(speed = 12f))
        assertEquals(before + 1, w.driving.writes)
        assertEquals(1, w.driving.get().sessions.first { it.state == DrivingSessionState.Active }.evidence.sampleCount)
    }

    @Test
    fun `an abandoned session keeps the evidence that was pending when it was found`() = world { w ->
        w.service.startSession(me)
        w.service.recordSample(sample(speed = 12f))
        now = start.plusSeconds(5); w.service.recordSample(sample(speed = 12f))
        assertEquals(1, w.driving.get().sessions.single().evidence.sampleCount)
        now = start.plus(Duration.ofHours(3))
        w.service.evaluate()
        val abandoned = w.driving.get().sessions.single()
        assertEquals(DrivingSessionState.Abandoned, abandoned.state)
        assertEquals(2, abandoned.evidence.sampleCount)
        assertEquals(start.plusSeconds(5).plus(Duration.ofHours(2)), abandoned.endedAt)
    }

    // ---- interactions --------------------------------------------------------------------------

    @Test
    fun `interactions are counted only during a session and only when the person allows it - and the source is collected exactly then`() = world { w ->
        assertEquals(0, w.interactions.collectors)
        w.interactions.emit(InteractionKind.ScreenOn)
        advanceUntilIdle()

        val s = w.service.startSession(me).getOrNull()!!
        advanceUntilIdle()
        assertEquals(1, w.interactions.collectors)
        w.interactions.emit(InteractionKind.ScreenOn)
        w.interactions.emit(InteractionKind.ScreenOn)
        advanceUntilIdle()
        // The app coming to the front is an interaction; the initial state is not.
        w.foreground.set(true)
        advanceUntilIdle()
        val counted = w.driving.get().sessions.single().interactions
        assertEquals(2, counted.screenOn)
        assertEquals(1, counted.appOpened)
        assertEquals(3, counted.total)

        // Awareness off: the source is not even collected — the screen receiver is gone — and nothing more is counted.
        w.service.setPreferences(me) { it.copy(distractionAwareness = false) }
        advanceUntilIdle()
        assertEquals(0, w.interactions.collectors)
        w.interactions.emit(InteractionKind.ScreenOn)
        advanceUntilIdle()
        assertEquals(2, w.driving.get().sessions.single().interactions.screenOn)
        // Back on: collected again, counted again.
        w.service.setPreferences(me) { it.copy(distractionAwareness = true) }
        advanceUntilIdle()
        assertEquals(1, w.interactions.collectors)
        w.interactions.emit(InteractionKind.ScreenOn)
        advanceUntilIdle()
        assertEquals(3, w.driving.get().sessions.single().interactions.screenOn)

        w.service.endSession(me, s.id)
        advanceUntilIdle()
        assertEquals(0, w.interactions.collectors)
        w.interactions.emit(InteractionKind.ScreenOn)
        advanceUntilIdle()
        assertEquals(3, w.driving.get().sessions.single().interactions.screenOn)
    }

    @Test
    fun `starting twice never attaches twice, and abandonment detaches`() = world { w ->
        w.service.startSession(me)
        advanceUntilIdle()
        w.service.startSession(me) // refused
        advanceUntilIdle()
        assertEquals(1, w.interactions.collectors)
        now = start.plus(Duration.ofHours(3))
        w.service.evaluate()
        advanceUntilIdle()
        assertEquals(0, w.interactions.collectors)
    }

    // ---- sharing -------------------------------------------------------------------------------

    @Test
    fun `sharing is a grant the evaluator checks - role-blind, one circle at a time, revocable, never a location grant`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me, ali))
        val work = w.familyOwnedBy(ali, listOf(me))
        assertEquals(Decision.Denied(DenialReason.NoDrivingGrant), w.service.authorizeView(sara, me, family.id))

        val g = w.service.share(me, family.id).getOrNull()!!
        assertEquals(Decision.Allowed(Basis.DrivingGrant), w.service.authorizeView(sara, me, family.id))
        assertEquals(Decision.Allowed(Basis.DrivingGrant), w.service.authorizeView(ali, me, family.id))
        assertEquals(Decision.Denied(DenialReason.NoDrivingGrant), w.service.authorizeView(ali, me, work.id))
        assertEquals(setOf(sara, ali), w.service.audienceOf(me))
        assertEquals(g, w.service.share(me, family.id).getOrNull())

        // Sharing with Work replaces Family: one audience at a time.
        w.service.share(me, work.id)
        assertEquals(Decision.Denied(DenialReason.DrivingGrantRevoked), w.service.authorizeView(sara, me, family.id))
        assertEquals(Decision.Allowed(Basis.DrivingGrant), w.service.authorizeView(ali, me, work.id))
        assertEquals(setOf(ali), w.service.audienceOf(me))

        // A removed viewer, or a viewer in another circle, sees nothing; the owner has no special say.
        assertTrue(w.members.remove(ali, work.id, me).isOk)
        assertEquals(Decision.Denied(DenialReason.TargetNotActiveMember), w.service.authorizeView(ali, me, work.id))
        assertTrue(w.service.audienceOf(me).isEmpty())

        w.service.stopSharing(me)
        assertNull(w.service.visibleTo(me).share)
        assertEquals(2, w.events.count { it is DrivingEvent.ShareGranted })
        assertEquals(2, w.events.count { it is DrivingEvent.ShareRevoked })
    }

    @Test
    fun `sharing needs an active membership of an active circle`() = world { w ->
        val c = w.familyOwnedBy(sara)
        assertEquals(DrivingError.Denied(DenialReason.NotAMember), w.service.share(me, c.id).errorOrNull())
        assertTrue(w.circles.dissolve(sara, c.id).isOk)
        assertEquals(DrivingError.Denied(DenialReason.CircleNotActive), w.service.share(sara, c.id).errorOrNull())
    }

    // ---- storage -------------------------------------------------------------------------------

    @Test
    fun `an untrusted store refuses to start and records nothing`() = world { w ->
        w.driving.setStatus(DrivingStoreStatus.Corrupt)
        assertEquals(DrivingError.StorageUnavailable, w.service.startSession(me).errorOrNull())
        assertTrue(w.events.isEmpty())
        assertNotNull(w.service.visibleTo(me))
    }
}
