package com.cirava.app.domain.safety

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.safety.service.OkayResult
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.testing.MemorySafetyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * The service over the real circle services and the in-memory store: who may do what,
 * what each call records, that a deadline is found once however late, and that the
 * audit stream says exactly what happened (docs/adr/0019, 0020).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SafetyServiceTest {

    private val start = Instant.parse("2026-09-16T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val ali = AccountId("acct_ali")

    private inner class World(scope: CoroutineScope) {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val safetyRepo = MemorySafetyRepository()
        val foreground = AppForegroundState()
        val service = SafetyService(safetyRepo, repo, authz, foreground, clock, scope).also { it.start() }

        suspend fun familyOwnedBy(owner: AccountId, others: List<AccountId> = emptyList()): Circle {
            val c = circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!
            others.forEach { who ->
                val inv = invitations.create(owner, c.id, recipient = who).getOrNull()!!
                assertTrue(invitations.accept(who, inv.token).isOk)
            }
            return c
        }

        val events get() = safetyRepo.appended
    }

    private fun world(block: suspend TestScope.(World) -> Unit) = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val w = World(scope)
        advanceUntilIdle()
        try { block(w) } finally { scope.cancel() }
    }

    private val hour: Duration = Duration.ofHours(1)

    // ---- starting ---------------------------------------------------------------------------

    @Test
    fun `a member starts a check-in against their circle - with the audience recorded and an event appended`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, "  back by ten  ", hour).getOrNull()!!
        assertEquals(me, s.subject)
        assertEquals(c.id, s.audience)
        assertEquals("back by ten", s.note)
        assertEquals(start.plus(hour), s.expectedUntil)
        assertEquals(SafetySessionState.Active, s.state)
        assertEquals(listOf(SafetyEvent.SessionStarted(me, c.id, start, s.id)), w.events)
        assertEquals(s, w.service.visibleTo(me).activeSession)
    }

    @Test
    fun `only one running session per person`() = world { w ->
        val c = w.familyOwnedBy(me)
        assertTrue(w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).isOk)
        assertEquals(SafetyError.SessionAlreadyActive, w.service.start(me, c.id, SafetySessionKind.Journey("home"), null, hour).errorOrNull())
    }

    @Test
    fun `a stranger, an invitee and an expired circle cannot start, duration and note are bounded`() = world { w ->
        val c = w.familyOwnedBy(sara)
        assertEquals(SafetyError.Denied(DenialReason.NotAMember), w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).errorOrNull())
        w.invitations.create(sara, c.id, recipient = me)
        assertEquals(SafetyError.Denied(DenialReason.MembershipNotActive), w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).errorOrNull())

        val temp = w.circles.create(me, "Trip", CircleKind.Temporary(start.plusSeconds(60))).getOrNull()!!
        now = start.plusSeconds(61)
        assertEquals(SafetyError.Denied(DenialReason.CircleNotActive), w.service.start(me, temp.id, SafetySessionKind.CheckIn, null, hour).errorOrNull())

        val mine = w.familyOwnedBy(me)
        assertTrue(w.service.start(me, mine.id, SafetySessionKind.CheckIn, null, Duration.ofMinutes(4)).errorOrNull() is SafetyError.InvalidInput)
        assertTrue(w.service.start(me, mine.id, SafetySessionKind.CheckIn, null, Duration.ofHours(25)).errorOrNull() is SafetyError.InvalidInput)
        assertTrue(w.service.start(me, mine.id, SafetySessionKind.CheckIn, "x".repeat(121), hour).errorOrNull() is SafetyError.InvalidInput)
        assertEquals(SafetyError.CircleNotFound, w.service.start(me, com.cirava.app.domain.circle.CircleId("nope"), SafetySessionKind.CheckIn, null, hour).errorOrNull())
        assertTrue(w.events.isEmpty())
    }

    // ---- ending -------------------------------------------------------------------------------

    @Test
    fun `I'm okay completes a running session, nobody else can, and it cannot be completed twice`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plusSeconds(600)
        assertEquals(SafetyError.Denied(DenialReason.NotTheSubject), w.service.complete(sara, s.id).errorOrNull())
        val result = w.service.confirmOkay(me).getOrNull()!!
        val done = (result as OkayResult.SessionCompleted).session
        assertEquals(SafetySessionState.Completed, done.state)
        assertEquals(now, done.endedAt)
        assertEquals(SafetyError.InvalidSessionTransition(SafetySessionState.Completed, SafetySessionState.Completed), w.service.complete(me, s.id).errorOrNull())
        assertEquals(SafetyError.InvalidSessionTransition(SafetySessionState.Completed, SafetySessionState.Cancelled), w.service.cancel(me, s.id).errorOrNull())
        assertEquals(listOf(SafetyEvent.SessionStarted(me, c.id, start, s.id), SafetyEvent.SessionCompleted(me, c.id, now, s.id)), w.events)
        assertNull(w.service.visibleTo(me).activeSession)
        assertEquals(SafetyError.SessionNotFound, w.service.confirmOkay(me).errorOrNull())
    }

    @Test
    fun `cancelling ends the session without an alert and records why`() = world { w ->
        val c = w.familyOwnedBy(me)
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        val cancelled = w.service.cancel(me, s.id).getOrNull()!!
        assertEquals(SafetySessionState.Cancelled, cancelled.state)
        now = start.plus(hour).plusSeconds(1)
        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertTrue(w.safetyRepo.getAlerts().isEmpty())
        assertEquals(listOf(SafetyEvent.SessionStarted(me, c.id, start, s.id), SafetyEvent.SessionCancelled(me, c.id, start, s.id)), w.events)
    }

    // ---- deadlines ----------------------------------------------------------------------------

    @Test
    fun `a passed deadline is recorded once, however many times and however late it is evaluated`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val s = w.service.start(me, c.id, SafetySessionKind.Journey("the station"), null, hour).getOrNull()!!
        now = start.plus(hour).minusMillis(1)
        assertTrue(w.service.evaluateDeadlines().isEmpty())

        // Found nine hours late, as if the app had been closed all night.
        now = start.plus(hour).plusSeconds(9 * 3600)
        val raised = w.service.evaluateDeadlines()
        val alert = raised.single()
        assertEquals(SafetyAlertCause.MissedCheckIn(s.id), alert.cause)
        assertEquals(me, alert.subject)
        assertEquals(mapOf(sara to DeliveryStatus.AwaitingRemoteCapability, ali to DeliveryStatus.AwaitingRemoteCapability), alert.deliveries)
        val missed = w.safetyRepo.getSession(s.id)!!
        assertEquals(SafetySessionState.Missed, missed.state)
        assertEquals(s.expectedUntil, missed.endedAt)
        assertEquals(now, missed.missedObservedAt)

        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertTrue(w.service.evaluateDeadlines(now.plusSeconds(3600)).isEmpty())
        assertEquals(1, w.safetyRepo.getAlerts().size)
        assertEquals(
            listOf(SafetyEvent.SessionStarted(me, c.id, start, s.id), SafetyEvent.SessionMissed(me, c.id, now, s.id, alert.id, s.expectedUntil)),
            w.events
        )
    }

    @Test
    fun `any read evaluates deadlines, and the foreground does too`() = world { w ->
        val c = w.familyOwnedBy(me)
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour)
        assertNull(w.service.visibleTo(me).activeSession)
        assertEquals(SafetySessionState.Missed, w.safetyRepo.getSession(s.id)!!.state)

        val s2 = run {
            now = now.plusSeconds(10)
            w.service.confirmOkay(me) // resolves the first alert
            w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        }
        now = now.plus(hour)
        w.foreground.set(true)
        advanceUntilIdle()
        assertEquals(SafetySessionState.Missed, w.safetyRepo.getSession(s2.id)!!.state)
    }

    @Test
    fun `a late I'm okay resolves the alert and never rewrites the missed session`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour).plusSeconds(120)
        val alert = w.service.evaluateDeadlines().single()
        assertEquals(SafetyError.InvalidSessionTransition(SafetySessionState.Missed, SafetySessionState.Completed), w.service.complete(me, s.id).errorOrNull())
        val result = w.service.confirmOkay(me).getOrNull()!!
        val resolved = (result as OkayResult.AlertResolved).alert
        assertEquals(SafetyAlertState.Resolved, resolved.state)
        assertEquals(SafetyAlertResolution.ConfirmedOkay, resolved.resolution)
        assertEquals(SafetySessionState.Missed, w.safetyRepo.getSession(s.id)!!.state)
        assertEquals(SafetyEvent.AlertResolved(me, c.id, now, alert.id, SafetyAlertResolution.ConfirmedOkay), w.events.last())
        assertEquals(SafetyError.InvalidAlertTransition(SafetyAlertState.Resolved, SafetyAlertState.Resolved), w.service.resolve(me, alert.id, SafetyAlertResolution.Withdrawn).errorOrNull())
    }

    // ---- help ---------------------------------------------------------------------------------

    @Test
    fun `asking for help records one open alert per circle, a repeat returns it, not a second`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val first = w.service.requestHelp(me, c.id).getOrNull()!!
        assertEquals(SafetyAlertCause.HelpRequested, first.cause)
        assertEquals(setOf(sara, ali), first.deliveries.keys)
        assertTrue(first.deliveries.values.all { it == DeliveryStatus.AwaitingRemoteCapability })
        now = start.plusSeconds(30)
        assertEquals(first, w.service.requestHelp(me, c.id).getOrNull())
        assertEquals(1, w.events.size)
        assertEquals(SafetyEvent.HelpRequested(me, c.id, start, first.id), w.events.single())
        // Withdrawn, a new request is a new alert.
        w.service.resolve(me, first.id, SafetyAlertResolution.Withdrawn)
        val second = w.service.requestHelp(me, c.id).getOrNull()!!
        assertFalse(first.id == second.id)
    }

    @Test
    fun `help cannot be requested by a non-member or in an ended circle`() = world { w ->
        val c = w.familyOwnedBy(sara)
        assertEquals(SafetyError.Denied(DenialReason.NotAMember), w.service.requestHelp(me, c.id).errorOrNull())
        w.circles.dissolve(sara, c.id)
        assertEquals(SafetyError.Denied(DenialReason.CircleNotActive), w.service.requestHelp(sara, c.id).errorOrNull())
    }

    // ---- acknowledging and viewing ------------------------------------------------------------

    @Test
    fun `an audience member acknowledges once, the subject cannot, a removed member cannot, the owner has no special say`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val alert = w.service.requestHelp(me, c.id).getOrNull()!!
        assertEquals(SafetyError.Denied(DenialReason.CannotActOnSelf), w.service.acknowledge(me, alert.id).errorOrNull())

        now = start.plusSeconds(5)
        val acked = w.service.acknowledge(ali, alert.id).getOrNull()!!
        assertEquals(SafetyAlertState.Acknowledged, acked.state)
        assertEquals(listOf(Acknowledgement(ali, now)), acked.acknowledgements)
        assertEquals(DeliveryStatus.Acknowledged, acked.deliveries[ali])
        assertEquals(DeliveryStatus.AwaitingRemoteCapability, acked.deliveries[sara])
        assertEquals(acked, w.service.acknowledge(ali, alert.id).getOrNull())
        assertEquals(1, w.events.count { it is SafetyEvent.AlertAcknowledged })

        // Sara (the owner) acknowledges on the same footing as Ali.
        val both = w.service.acknowledge(sara, alert.id).getOrNull()!!
        assertEquals(2, both.acknowledgements.size)
        // Only the subject resolves.
        assertEquals(SafetyError.Denied(DenialReason.NotTheSubject), w.service.resolve(sara, alert.id, SafetyAlertResolution.ConfirmedOkay).errorOrNull())

        // Removed from the circle, Ali can neither see nor act.
        assertTrue(w.members.remove(sara, c.id, ali).isOk)
        assertNull(w.service.alertVisibleTo(ali, alert.id))
        assertEquals(SafetyError.Denied(DenialReason.MembershipNotActive), w.service.acknowledge(ali, alert.id).errorOrNull())
        assertTrue(w.service.visibleTo(ali).alerts.isEmpty())
    }

    @Test
    fun `visibility follows the audience circle, not every circle I share with the subject`() = world { w ->
        val family = w.familyOwnedBy(me, listOf(sara))
        val work = w.circles.create(me, "Work", CircleKind.Permanent).getOrNull()!!
        val inv = w.invitations.create(me, work.id, recipient = ali).getOrNull()!!
        w.invitations.accept(ali, inv.token)
        val alert = w.service.requestHelp(me, family.id).getOrNull()!!
        assertNotNull(w.service.alertVisibleTo(sara, alert.id))
        assertNull(w.service.alertVisibleTo(ali, alert.id))
        assertEquals(listOf(alert.id), w.service.visibleTo(sara).alerts.map { it.id })
        assertTrue(w.service.visibleTo(ali).alerts.isEmpty())
        assertNull(w.service.alertVisibleTo(sara, SafetyAlertId("missing")))
    }

    // ---- storage -------------------------------------------------------------------------------

    @Test
    fun `an untrusted store refuses to record anything and says so`() = world { w ->
        val c = w.familyOwnedBy(me)
        w.safetyRepo.setStatus(SafetyStoreStatus.Corrupt)
        assertEquals(SafetyError.StorageUnavailable, w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).errorOrNull())
        assertEquals(SafetyError.StorageUnavailable, w.service.requestHelp(me, c.id).errorOrNull())
        assertTrue(w.events.isEmpty())
    }
}
