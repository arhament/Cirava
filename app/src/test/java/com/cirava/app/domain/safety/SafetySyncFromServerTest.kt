package com.cirava.app.domain.safety

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.AppForegroundState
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional

/**
 * The phone adopting the server's safety state (recovery audit R1). Before this, nothing in the app
 * read `SafetySyncGateway.state` at all; every case below is something a person could not see.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SafetySyncFromServerTest {

    private val start = Instant.parse("2026-10-28T12:00:00Z")
    private var now = start
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val me = AccountId("acct_me")
    private val sara = AccountId("acct_sara")
    private val hour: Duration = Duration.ofHours(1)

    /** The server, scripted: what [state] answers is the test's to set; every write is recorded. */
    private class ScriptedServer : SafetySyncGateway {
        var answer: RemoteSafetyState? = RemoteSafetyState(emptyList(), emptyList())
        /** False: every call fails as an unreachable server's would. */
        var reachable = true
        val publishedSessions = mutableListOf<SafetySession>()
        val publishedAlerts = mutableListOf<SafetyAlert>()
        val ended = mutableListOf<SafetySession>()
        val resolved = mutableListOf<SafetyAlertId>()
        private fun up() { if (!reachable) throw java.io.IOException("unreachable") }
        override suspend fun publish(alert: SafetyAlert, recipients: Set<AccountId>): Map<AccountId, DeliveryStatus> {
            up(); publishedAlerts += alert; return emptyMap()
        }
        override suspend fun publishSession(session: SafetySession): Boolean { up(); publishedSessions += session; return true }
        override suspend fun publishSessionEnd(session: SafetySession): Boolean { up(); ended += session; return true }
        override suspend fun acknowledge(alertId: SafetyAlertId): Boolean { up(); return true }
        override suspend fun resolve(alertId: SafetyAlertId, resolution: SafetyAlertResolution): Boolean { up(); resolved += alertId; return true }
        override suspend fun state(circleId: CircleId): RemoteSafetyState? = if (reachable) answer else null
    }

    private inner class World(scope: CoroutineScope) {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val safetyRepo = MemorySafetyRepository()
        val server = ScriptedServer()
        val service = SafetyService(safetyRepo, repo, authz, AppForegroundState(), Optional.of(server), clock, scope).also { it.start() }

        suspend fun family(): Circle {
            val c = circles.create(me, "Family", CircleKind.Permanent).getOrNull()!!
            val inv = invitations.create(me, c.id, recipient = sara).getOrNull()!!
            assertTrue(invitations.accept(sara, inv.token).isOk)
            return c
        }
    }

    private fun world(block: suspend TestScope.(World) -> Unit) = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val w = World(scope)
        advanceUntilIdle()
        try { block(w) } finally { scope.cancel() }
    }

    @Test
    fun `a check-in cancelled while the server is unreachable is remembered as unsent and delivered when it answers`() = world { w ->
        // Found on the phone: the cancel said "Check-in cancelled.", never reached the server, and the
        // server later told the circle she had missed it.
        val c = w.family()
        val mine = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertFalse(w.service.unsentToServer.value)

        w.server.reachable = false
        assertTrue(w.service.cancel(me, mine.id).isOk)
        assertTrue("the failed send is remembered", w.service.unsentToServer.value)
        assertTrue(w.server.ended.isEmpty())

        // Still down: a resend pass cannot read the circle, so it stays unsent.
        assertFalse(w.service.deliverUnsent(me, listOf(c.id)))
        assertTrue(w.service.unsentToServer.value)

        // Back: the server still holds the session as running, and the end is sent again.
        w.server.reachable = true
        w.server.answer = RemoteSafetyState(listOf(mine), emptyList())
        assertTrue(w.service.deliverUnsent(me, listOf(c.id)))
        assertEquals(SafetySessionState.Cancelled, w.server.ended.single().state)
        assertFalse(w.service.unsentToServer.value)
    }

    @Test
    fun `after the process dies, a fresh service with no memory of the failure still finds and sends the lost cancel`() = world { w ->
        // What the background delivery job relies on: it runs in a new process, where nothing
        // remembers that a send failed, so the resend has to come from comparing records.
        val c = w.family()
        val mine = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        w.server.reachable = false
        assertTrue(w.service.cancel(me, mine.id).isOk)

        val reborn = SafetyService(w.safetyRepo, w.repo, w.authz, AppForegroundState(), Optional.of(w.server), clock, CoroutineScope(Job()))
        assertFalse("a new process knows nothing failed", reborn.unsentToServer.value)
        w.server.reachable = true
        w.server.answer = RemoteSafetyState(listOf(mine), emptyList())
        assertTrue(reborn.deliverUnsent(me, listOf(c.id)))
        assertEquals(listOf(SafetySessionState.Cancelled), w.server.ended.map { it.state })
    }

    @Test
    fun `an I'm okay given offline reaches the server on the next pass`() = world { w ->
        val c = w.family()
        val help = w.service.requestHelp(me, c.id).getOrNull()!!
        w.server.reachable = false
        assertTrue(w.service.resolve(me, help.id, SafetyAlertResolution.ConfirmedOkay).isOk)
        assertTrue(w.service.unsentToServer.value)

        w.server.reachable = true
        w.server.answer = RemoteSafetyState(emptyList(), listOf(help))
        assertTrue(w.service.deliverUnsent(me, listOf(c.id)))
        assertEquals(listOf(help.id), w.server.resolved)
    }

    @Test
    fun `somebody else's request for help reaches this phone, and is announced as one`() = world { w ->
        val c = w.family()
        val help = SafetyAlert(SafetyAlertId("srv-a1"), sara, c.id, SafetyAlertCause.HelpRequested, start, deliveries = mapOf(me to DeliveryStatus.Sent))
        w.server.answer = RemoteSafetyState(emptyList(), listOf(help))

        assertTrue(w.service.syncFromServer(me, c.id))

        assertEquals(help, w.safetyRepo.getAlert(help.id))
        assertEquals(listOf(SafetyEvent.HelpRequested(sara, c.id, start, help.id)), w.safetyRepo.appended)
        assertEquals(help, w.service.alertVisibleTo(me, help.id))
        // Reading it again is not news.
        w.service.syncFromServer(me, c.id)
        assertEquals(1, w.safetyRepo.appended.size)
    }

    @Test
    fun `a check-in the server completed on arrival ends here too, and keeps what it was watching`() = world { w ->
        val c = w.family()
        val watch = SafetyWatch.ArrivingAtPlace("place-home")
        val mine = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour, watch).getOrNull()!!
        assertEquals("the server is told what ends it", watch, w.server.publishedSessions.single().watching)
        w.safetyRepo.appended.clear()

        now = start.plusSeconds(600)
        w.server.answer = RemoteSafetyState(listOf(mine.copy(watching = null, state = SafetySessionState.Completed, endedAt = now)), emptyList())
        assertTrue(w.service.syncFromServer(me, c.id))

        val local = w.safetyRepo.getSession(mine.id)!!
        assertEquals(SafetySessionState.Completed, local.state)
        assertEquals(watch, local.watching)
        assertEquals(listOf(SafetyEvent.SessionCompleted(me, c.id, now, mine.id)), w.safetyRepo.appended)

        // And the deadline passing afterwards raises nothing.
        now = start.plus(hour).plusSeconds(60)
        assertTrue(w.service.evaluateDeadlines().isEmpty())
    }

    @Test
    fun `one miss noticed by both the phone and the server becomes the server's one alert`() = world { w ->
        val c = w.family()
        val mine = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour).plusSeconds(30)
        val phoneAlert = w.service.evaluateDeadlines().single()
        val missed = w.safetyRepo.getSession(mine.id)!!
        w.safetyRepo.appended.clear()

        val serverAlert = SafetyAlert(SafetyAlertId("srv-miss"), me, c.id, SafetyAlertCause.MissedCheckIn(mine.id), start.plus(hour), deliveries = mapOf(sara to DeliveryStatus.Sent))
        w.server.answer = RemoteSafetyState(listOf(missed), listOf(serverAlert))
        assertTrue(w.service.syncFromServer(me, c.id))

        assertEquals("one alert, under the server's id", listOf(serverAlert), w.safetyRepo.getAlerts())
        assertEquals(null, w.safetyRepo.getAlert(phoneAlert.id))
        assertTrue("already announced here; adopting the id is not news", w.safetyRepo.appended.isEmpty())
    }

    @Test
    fun `a miss judged offline is withdrawn here when the server knows she was fine`() = world { w ->
        val c = w.family()
        val mine = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour).plusSeconds(30)
        val phoneAlert = w.service.evaluateDeadlines().single()
        w.server.publishedAlerts.clear()

        // She confirmed from another device before the deadline; the server refused this phone's miss.
        val completed = mine.copy(state = SafetySessionState.Completed, endedAt = start.plusSeconds(1200))
        w.server.answer = RemoteSafetyState(listOf(completed), emptyList())
        assertTrue(w.service.syncFromServer(me, c.id))

        assertEquals(SafetySessionState.Completed, w.safetyRepo.getSession(mine.id)!!.state)
        val closed = w.safetyRepo.getAlert(phoneAlert.id)!!
        assertEquals(SafetyAlertState.Resolved, closed.state)
        assertEquals(SafetyAlertResolution.ConfirmedOkay, closed.resolution)
        assertTrue("never re-sent as an alarm", w.server.publishedAlerts.isEmpty())
    }

    @Test
    fun `an acknowledgement made on somebody else's phone reaches the subject`() = world { w ->
        val c = w.family()
        val help = w.service.requestHelp(me, c.id).getOrNull()!!
        w.safetyRepo.appended.clear()
        val seen = help.copy(
            state = SafetyAlertState.Acknowledged,
            acknowledgements = listOf(Acknowledgement(sara, start.plusSeconds(40))),
            deliveries = mapOf(sara to DeliveryStatus.Acknowledged)
        )
        w.server.answer = RemoteSafetyState(emptyList(), listOf(seen))

        assertTrue(w.service.syncFromServer(me, c.id))

        assertEquals(seen, w.safetyRepo.getAlert(help.id))
        assertEquals(listOf(SafetyEvent.AlertAcknowledged(me, c.id, start.plusSeconds(40), help.id, sara)), w.safetyRepo.appended)
    }

    @Test
    fun `what never reached the server is sent again, and nothing is deleted for being absent there`() = world { w ->
        val c = w.family()
        val session = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        w.server.publishedSessions.clear()
        w.server.answer = RemoteSafetyState(emptyList(), emptyList())

        assertTrue(w.service.syncFromServer(me, c.id))

        assertEquals(listOf(session), w.server.publishedSessions)
        assertEquals(session, w.safetyRepo.getSession(session.id))
    }

    @Test
    fun `a deviation is raised once per watched journey, and only for one`() = world { w ->
        val c = w.family()
        val plain = w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        assertTrue("a check-in that watches no trip has no route to leave", w.service.raiseDeviation(me, plain.id) is SafetyOutcome.Err)
        w.service.cancel(me, plain.id)

        val journey = w.service.start(me, c.id, SafetySessionKind.Journey("The clinic"), null, hour, SafetyWatch.Trip("trip-1")).getOrNull()!!
        w.safetyRepo.appended.clear()
        val first = w.service.raiseDeviation(me, journey.id).getOrNull()!!
        val again = w.service.raiseDeviation(me, journey.id).getOrNull()!!

        assertEquals(first.id, again.id)
        assertEquals(SafetyAlertCause.RouteDeviation(journey.id), first.cause)
        assertEquals(listOf(SafetyEvent.RouteDeviated(me, c.id, start, journey.id, first.id)), w.safetyRepo.appended)
        assertEquals("sent to the server like any alert", first.id, w.server.publishedAlerts.last().id)
        assertTrue("the journey keeps running: a deviation is not a verdict", w.safetyRepo.getSession(journey.id)!!.state == SafetySessionState.Active)
        assertTrue("somebody else cannot raise it", w.service.raiseDeviation(sara, journey.id) is SafetyOutcome.Err)
    }

    @Test
    fun `a server deviation alert for somebody else is announced, and does not stand in for their miss`() = world { w ->
        val c = w.family()
        val journey = SafetySession(SafetySessionId("srv-s1"), sara, c.id, SafetySessionKind.Journey("Home"), null, start, start.plus(hour))
        val deviation = SafetyAlert(SafetyAlertId("srv-dev"), sara, c.id, SafetyAlertCause.RouteDeviation(journey.id), start.plusSeconds(600), deliveries = mapOf(me to DeliveryStatus.Sent))
        w.server.answer = RemoteSafetyState(listOf(journey), listOf(deviation))

        assertTrue(w.service.syncFromServer(me, c.id))
        assertTrue(w.safetyRepo.appended.contains(SafetyEvent.RouteDeviated(sara, c.id, deviation.createdAt, journey.id, deviation.id)))

        val miss = SafetyAlert(SafetyAlertId("srv-miss"), sara, c.id, SafetyAlertCause.MissedCheckIn(journey.id), start.plus(hour), deliveries = mapOf(me to DeliveryStatus.Sent))
        w.server.answer = RemoteSafetyState(listOf(journey), listOf(deviation, miss))
        assertTrue(w.service.syncFromServer(me, c.id))
        assertEquals("both kept: one per session per cause", setOf(deviation.id, miss.id), w.safetyRepo.getAlerts().map { it.id }.toSet())
    }

    @Test
    fun `a server that cannot be reached changes nothing and says so`() = world { w ->
        val c = w.family()
        w.service.start(me, c.id, SafetySessionKind.CheckIn, null, hour)
        val before = w.safetyRepo.getSessions() to w.safetyRepo.getAlerts()
        w.server.answer = null

        assertFalse(w.service.syncFromServer(me, c.id))
        assertEquals(before, w.safetyRepo.getSessions() to w.safetyRepo.getAlerts())
    }
}
