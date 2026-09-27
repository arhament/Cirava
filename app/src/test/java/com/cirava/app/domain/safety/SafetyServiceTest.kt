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
        val service = SafetyService(safetyRepo, repo, authz, foreground, java.util.Optional.empty(), clock, scope).also { it.start() }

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
        val done = w.service.complete(me, s.id).getOrNull()!!
        assertEquals(SafetySessionState.Completed, done.state)
        assertEquals(now, done.endedAt)
        assertEquals(SafetyError.InvalidSessionTransition(SafetySessionState.Completed, SafetySessionState.Completed), w.service.complete(me, s.id).errorOrNull())
        assertEquals(SafetyError.InvalidSessionTransition(SafetySessionState.Completed, SafetySessionState.Cancelled), w.service.cancel(me, s.id).errorOrNull())
        assertEquals(listOf(SafetyEvent.SessionStarted(me, c.id, start, s.id), SafetyEvent.SessionCompleted(me, c.id, now, s.id)), w.events)
        assertNull(w.service.visibleTo(me).activeSession)
        assertEquals(SafetyError.SessionNotFound, w.service.complete(me, SafetySessionId("gone")).errorOrNull())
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
            w.service.resolve(me, w.safetyRepo.getAlerts().single().id, SafetyAlertResolution.ConfirmedOkay)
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
        val resolved = w.service.resolve(me, alert.id, SafetyAlertResolution.ConfirmedOkay).getOrNull()!!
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

    // ---- hardening: the subject's own record after membership loss (ADR 0019 amendment) ----

    @Test
    fun `a subject who leaves the circle can still complete or cancel their own session`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertTrue(w.members.leave(me, c.id).isOk)
        now = start.plusSeconds(60)
        val done = w.service.complete(me, s.id).getOrNull()!!
        assertEquals(SafetySessionState.Completed, done.state)
        assertEquals(SafetyEvent.SessionCompleted(me, c.id, now, s.id), w.events.last())
        // Nothing lingers: a new check-in elsewhere is possible at once.
        val mine = w.circles.create(me, "Friends", CircleKind.Permanent).getOrNull()!!
        assertTrue(w.service.start(me, mine.id, SafetySessionKind.CheckIn, null, hour).isOk)
    }

    @Test
    fun `a removed subject can still cancel, and can still resolve the alert their miss raised`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertTrue(w.members.remove(sara, c.id, me).isOk)
        now = start.plusSeconds(30)
        assertEquals(SafetySessionState.Cancelled, w.service.cancel(me, s.id).getOrNull()!!.state)

        // Again, this time missed after removal: the alert exists, the audience keeps it, and only I can close it.
        val friends = w.circles.create(ali, "Friends", CircleKind.Permanent).getOrNull()!!
        val inv = w.invitations.create(ali, friends.id, recipient = me).getOrNull()!!
        w.invitations.accept(me, inv.token)
        val s2 = w.service.start(me, friends.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertTrue(w.members.leave(me, friends.id).isOk)
        now = now.plus(hour).plusSeconds(1)
        val alert = w.service.evaluateDeadlines().single()
        assertEquals(SafetyAlertCause.MissedCheckIn(s2.id), alert.cause)
        assertNotNull(w.service.alertVisibleTo(me, alert.id))
        assertNotNull(w.service.alertVisibleTo(ali, alert.id))
        assertEquals(SafetyError.Denied(DenialReason.NotTheSubject), w.service.resolve(ali, alert.id, SafetyAlertResolution.ConfirmedOkay).errorOrNull())
        assertEquals(SafetyAlertState.Resolved, w.service.resolve(me, alert.id, SafetyAlertResolution.ConfirmedOkay).getOrNull()!!.state)
    }

    @Test
    fun `after the circle is dissolved or expires, the subject can close their record and the audience sees nothing`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val alert = w.service.requestHelp(me, c.id).getOrNull()!!
        assertTrue(w.circles.dissolve(sara, c.id).isOk)
        assertNull(w.service.alertVisibleTo(sara, alert.id))
        assertEquals(SafetyError.Denied(DenialReason.CircleNotActive), w.service.acknowledge(sara, alert.id).errorOrNull())
        assertNotNull(w.service.alertVisibleTo(me, alert.id))
        assertEquals(SafetyAlertState.Resolved, w.service.resolve(me, alert.id, SafetyAlertResolution.Withdrawn).getOrNull()!!.state)

        val trip = w.circles.create(me, "Trip", CircleKind.Temporary(start.plusSeconds(3600))).getOrNull()!!
        val s = w.service.start(me, trip.id, SafetySessionKind.CheckIn, null, Duration.ofMinutes(30)).getOrNull()!!
        now = start.plusSeconds(3601) // the circle has expired; the deadline too
        val missed = w.service.evaluateDeadlines().single()
        assertEquals(SafetyAlertCause.MissedCheckIn(s.id), missed.cause)
        assertEquals(SafetyAlertState.Resolved, w.service.resolve(me, missed.id, SafetyAlertResolution.ConfirmedOkay).getOrNull()!!.state)
        // But nothing new can be started against an ended circle.
        assertEquals(SafetyError.Denied(DenialReason.CircleNotActive), w.service.start(me, trip.id, SafetySessionKind.CheckIn, null, hour).errorOrNull())
    }

    @Test
    fun `losing a membership never hands the record to anyone else`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertTrue(w.members.remove(sara, c.id, me).isOk)
        listOf(sara, ali, AccountId("acct_stranger")).forEach { who ->
            assertTrue("$who", w.service.complete(who, s.id).errorOrNull() is SafetyError.Denied)
            assertTrue("$who", w.service.cancel(who, s.id).errorOrNull() is SafetyError.Denied)
        }
        assertEquals(SafetySessionState.Active, w.safetyRepo.getSession(s.id)!!.state)
    }

    // ---- hardening: exact alert targeting -------------------------------------------------------

    @Test
    fun `resolving targets exactly the alert named, leaves the other open, and repeats are refused without a second event`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val work = w.circles.create(ali, "Work", CircleKind.Permanent).getOrNull()!!
        val inv = w.invitations.create(ali, work.id, recipient = me).getOrNull()!!
        w.invitations.accept(me, inv.token)
        val first = w.service.requestHelp(me, family.id).getOrNull()!!
        now = start.plusSeconds(10)
        val second = w.service.requestHelp(me, work.id).getOrNull()!!
        assertEquals(2, w.service.visibleTo(me).openAlerts.size)

        val resolved = w.service.resolve(me, second.id, SafetyAlertResolution.ConfirmedOkay).getOrNull()!!
        assertEquals(second.id, resolved.id)
        assertEquals(SafetyAlertState.Open, w.safetyRepo.getAlert(first.id)!!.state)
        assertEquals(listOf(first.id), w.service.visibleTo(me).openAlerts.map { it.id })

        val eventsBefore = w.events.size
        assertEquals(SafetyError.InvalidAlertTransition(SafetyAlertState.Resolved, SafetyAlertState.Resolved), w.service.resolve(me, second.id, SafetyAlertResolution.ConfirmedOkay).errorOrNull())
        assertEquals(eventsBefore, w.events.size)
        assertEquals(1, w.events.count { it is SafetyEvent.AlertResolved })
    }

    // ---- hardening: a miss and its alert are one write ----------------------------------------------

    @Test
    fun `a failed write records neither the miss nor the alert, announces nothing, and the next evaluation succeeds once`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val s = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour)
        w.safetyRepo.failNextWrites = 1
        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertEquals(SafetySessionState.Active, w.safetyRepo.getSession(s.id)!!.state)
        assertTrue(w.safetyRepo.getAlerts().isEmpty())
        assertTrue(w.events.none { it is SafetyEvent.SessionMissed })

        now = start.plus(hour).plusSeconds(120)
        val alert = w.service.evaluateDeadlines().single()
        assertEquals(SafetySessionState.Missed, w.safetyRepo.getSession(s.id)!!.state)
        assertEquals(now, w.safetyRepo.getSession(s.id)!!.missedObservedAt)
        assertEquals(listOf(alert.id), w.safetyRepo.getAlerts().map { it.id })
        assertEquals(1, w.events.count { it is SafetyEvent.SessionMissed })
        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertEquals(1, w.events.count { it is SafetyEvent.SessionMissed })
    }

    @Test
    fun `a missed session found without its alert is repaired once, with one event, and never twice`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        // A record an older build could have left behind: Missed, no alert.
        val orphan = SafetySession(
            SafetySessionId("orphan"), me, c.id, SafetySessionKind.CheckIn, null,
            start.minusSeconds(7200), start.minusSeconds(3600), SafetySessionState.Missed, start.minusSeconds(3600), start.minusSeconds(3000)
        )
        w.safetyRepo.saveSession(orphan)
        val alert = w.service.evaluateDeadlines().single()
        assertEquals(SafetyAlertCause.MissedCheckIn(orphan.id), alert.cause)
        assertEquals(mapOf(sara to DeliveryStatus.AwaitingRemoteCapability), alert.deliveries)
        assertEquals(SafetyEvent.SessionMissed(me, c.id, start, orphan.id, alert.id, orphan.expectedUntil), w.events.single())
        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertTrue(w.service.visibleTo(me).alerts.size == 1)
        assertEquals(1, w.events.size)
        // The repair itself is atomic in the same sense: a failed write leaves it for next time.
        val orphan2 = orphan.copy(id = SafetySessionId("orphan2"))
        w.safetyRepo.saveSession(orphan2)
        w.safetyRepo.failNextWrites = 1
        assertTrue(w.service.evaluateDeadlines().isEmpty())
        assertEquals(1, w.safetyRepo.getAlerts().size)
        assertEquals(1, w.service.evaluateDeadlines().size)
        assertEquals(2, w.safetyRepo.getAlerts().size)
        assertEquals(2, w.events.size)
    }
}
