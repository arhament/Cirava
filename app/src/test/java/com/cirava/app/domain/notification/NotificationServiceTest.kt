package com.cirava.app.domain.notification

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.safety.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.event.CircleEventAdapter
import com.cirava.app.domain.event.SafetyEventAdapter
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.app.testing.MemorySafetyRepository
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.location.share.LocationSharingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The whole pipeline over the real circle services and a recording delivery: who is
 * addressed by which real service call, what reaches the platform, what stays in the
 * app, and what a tapped target resolves to after access changed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationServiceTest {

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

    private class Identity(initial: SessionState) : IdentityRepository {
        val state = MutableStateFlow(initial)
        override val sessionState: StateFlow<SessionState> = state.asStateFlow()
        override suspend fun awaitSessionState() = state.value
        override suspend fun beginSignIn(method: AuthenticationMethod) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private class RecordingDelivery : NotificationDelivery {
        val shown = mutableListOf<Notification>()
        val summaries = mutableListOf<Pair<String, Int>>()
        var channelsEnsured = 0
        override fun permission() = NotificationPermissionStatus.Granted
        override fun ensureChannels() { channelsEnsured += 1 }
        override fun show(notification: Notification, groupCount: Int, groupSummary: String?) { shown += notification }
        override fun showGroupSummaryOnly(groupKey: String, channel: NotificationChannelKind, groupCount: Int, groupSummary: String, target: NotificationTarget) {
            summaries += groupKey to groupCount
        }
    }

    private class Prefs(initial: NotificationPreferences = NotificationPreferences.Default) : NotificationPreferencesStore {
        val state = MutableStateFlow(initial)
        override val preferences: StateFlow<NotificationPreferences> = state.asStateFlow()
        override fun update(transform: (NotificationPreferences) -> NotificationPreferences) { state.value = transform(state.value) }
    }

    private inner class World(scope: CoroutineScope) {
        val session = Session(me, DeviceId("d"), AuthenticationMethod.Passkey, start, start.plusSeconds(3600))
        val identity = Identity(SessionState.Authenticated(session))
        val repo = LocalCircleRepository()
        val grants = LocalLocationShareRepository()
        val authz = CircleAuthorization(repo, clock)
        val circles = CircleService(repo, authz, clock)
        val members = MembershipService(repo, authz, clock)
        val invitations = InvitationService(repo, authz, clock)
        val sharing = LocationSharingService(repo, grants, clock)
        val delivery = RecordingDelivery()
        val prefs = Prefs()
        val foreground = AppForegroundState()
        val safety = MemorySafetyRepository()
        val safetyService = SafetyService(safety, repo, authz, foreground, clock, scope)
        val service = NotificationService(identity, repo, CircleEventAdapter(repo), safety, SafetyEventAdapter(repo), prefs, delivery, foreground, clock, ZoneOffset.UTC, scope).also { it.start() }
        val resolver = NotificationTargetResolver(identity, authz, safety)

        suspend fun familyOwnedBy(owner: AccountId, others: List<AccountId> = emptyList()): Circle {
            val c = circles.create(owner, "Family", CircleKind.Permanent).getOrNull()!!
            others.forEach { who ->
                val inv = invitations.create(owner, c.id, recipient = who).getOrNull()!!
                assertTrue(invitations.accept(who, inv.token).isOk)
            }
            return c
        }
    }

    /** Lets queued events reach the service, then forgets what they produced. */
    private fun TestScope.settle(w: World) {
        advanceUntilIdle()
        w.delivery.shown.clear()
        w.delivery.summaries.clear()
    }

    private fun world(block: suspend TestScope.(World) -> Unit) = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val w = World(scope)
        advanceUntilIdle()
        try { block(w) } finally { scope.cancel() }
    }

    // ---- addressing ---------------------------------------------------------------------

    @Test
    fun `my own actions never notify me`() = world { w ->
        val c = w.familyOwnedBy(me)
        w.circles.rename(me, c.id, "Us")
        val inv = w.invitations.create(me, c.id, recipient = sara).getOrNull()!!
        w.invitations.revoke(me, inv.id)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertTrue(w.service.inApp.value.isEmpty())
        assertTrue(w.service.recentDecisions.value.isEmpty())
    }

    @Test
    fun `an invitation addressed to me is delivered once, with a circle target and no names`() = world { w ->
        val c = w.familyOwnedBy(sara)
        w.invitations.create(sara, c.id, recipient = me)
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.InvitationReceived, n.event.kind)
        assertEquals(NotificationTarget.OpenCircle(c.id), n.target)
        assertEquals("You're invited", n.title)
        assertEquals("Someone invited you to join Family.", n.text)
        assertEquals(NotificationChannelKind.General, n.channel)
        assertEquals(1, w.delivery.channelsEnsured)
    }

    @Test
    fun `as a manager I hear who joined, as a plain member I do not`() = world { w ->
        val c = w.familyOwnedBy(me)
        val inv = w.invitations.create(me, c.id, recipient = sara).getOrNull()!!
        w.invitations.accept(sara, inv.token)
        advanceUntilIdle()
        assertEquals(listOf(EventKind.MemberJoined), w.delivery.shown.map { it.event.kind })

        // Now as a plain member of Sara's circle, someone else joining is not my business.
        val theirs = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        val inv2 = w.invitations.create(sara, theirs.id, recipient = ali).getOrNull()!!
        w.invitations.accept(ali, inv2.token)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
    }

    @Test
    fun `being removed reaches me as important, and after that the circle is silent`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        settle(w)
        w.members.remove(sara, c.id, me)
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.RemovedFromCircle, n.event.kind)
        assertEquals(EventPriority.Important, n.event.priority)
        assertEquals(NotificationChannelKind.Important, n.channel)

        settle(w)
        w.members.remove(sara, c.id, ali)
        w.circles.dissolve(sara, c.id)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
    }

    @Test
    fun `sharing granted and revoked reach the recipient on the important channel with a location target`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        val grant = w.sharing.grant(sara, c.id, me).getOrNull()!!
        now = start.plusSeconds(700) // past the dedup window, so the revocation is its own fact anyway
        w.sharing.revoke(sara, grant.id)
        advanceUntilIdle()
        assertEquals(listOf(EventKind.LocationShareGranted, EventKind.LocationShareRevoked), w.delivery.shown.map { it.event.kind })
        assertTrue(w.delivery.shown.all { it.channel == NotificationChannelKind.Important && it.target == NotificationTarget.OpenLocationSharing })
    }

    @Test
    fun `dissolution reaches every member once as a circle event, not once per membership`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        w.circles.dissolve(sara, c.id)
        advanceUntilIdle()
        assertEquals(listOf(EventKind.CircleDissolved), w.delivery.shown.map { it.event.kind })
    }

    // ---- policy through the service ---------------------------------------------------

    @Test
    fun `in the foreground the same event becomes an in-app line and nothing is posted`() = world { w ->
        w.foreground.set(true)
        val c = w.familyOwnedBy(sara)
        w.invitations.create(sara, c.id, recipient = me)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals("You're invited", w.service.inApp.value.single().title)
        w.service.dismissInApp(w.service.inApp.value.single().id)
        assertTrue(w.service.inApp.value.isEmpty())
    }

    @Test
    fun `a muted category is recorded as suppressed with its reason`() = world { w ->
        w.prefs.update { it.copy(circleEnabled = false) }
        val c = w.familyOwnedBy(sara)
        w.invitations.create(sara, c.id, recipient = me)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), w.service.recentDecisions.value.single().decision)
    }

    @Test
    fun `quiet hours hold an event and the foreground flushes it in-app`() = world { w ->
        w.prefs.update { it.copy(quiet = QuietPeriod(true, java.time.DayOfWeek.entries.toSet(), java.time.LocalTime.of(11, 0), java.time.LocalTime.of(13, 0))) }
        val c = w.familyOwnedBy(sara)
        w.invitations.create(sara, c.id, recipient = me)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), w.service.recentDecisions.value.first().decision)

        w.foreground.set(true)
        advanceUntilIdle()
        assertEquals(1, w.service.inApp.value.size)
        assertTrue(w.delivery.shown.isEmpty())
    }

    @Test
    fun `over budget the sixth routine update folds into the group summary`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        w.members.changeRole(sara, c.id, me, Role.Admin)
        settle(w)
        // A fresh budget window, then six people join a circle I help manage.
        now = start.plusSeconds(2 * 3600)
        repeat(6) { i ->
            val who = AccountId("acct_new_$i")
            val inv = w.invitations.create(sara, c.id, recipient = who).getOrNull()!!
            w.invitations.accept(who, inv.token)
            now = now.plusSeconds(1)
        }
        advanceUntilIdle()
        assertEquals(5, w.delivery.shown.size)
        assertEquals(listOf("circle:${c.id.value}"), w.delivery.summaries.map { it.first })
        assertTrue(w.delivery.shown.all { it.event.kind == EventKind.MemberJoined })
    }

    // ---- security -----------------------------------------------------------------------

    @Test
    fun `a session expiring in the background is a security notification, in the foreground it is not`() = world { w ->
        w.identity.state.value = SessionState.Expired(w.session)
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.SessionEnded(com.cirava.app.domain.event.SessionEndReason.Expired), n.event.kind)
        assertEquals(NotificationChannelKind.Security, n.channel)
        assertEquals(NotificationTarget.OpenSession, n.target)

        settle(w)
        w.identity.state.value = SessionState.Authenticated(w.session)
        w.foreground.set(true)
        advanceUntilIdle()
        w.identity.state.value = SessionState.Revoked
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertTrue(w.service.inApp.value.isEmpty())
        assertEquals(NotificationDecision.Suppress(DecisionReason.AppInForeground), w.service.recentDecisions.value.first().decision)
    }

    @Test
    fun `signing out is not a security event`() = world { w ->
        w.identity.signOut()
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
    }

    // ---- tapping ------------------------------------------------------------------------

    @Test
    fun `a tapped circle target is re-authorized now, not when the notification was made`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val target = NotificationTarget.OpenCircle(c.id)
        assertEquals(TargetResolution.Navigate(target), w.resolver.resolve(target))

        w.members.remove(sara, c.id, me)
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(target))
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(NotificationTarget.OpenCircle(com.cirava.app.domain.circle.CircleId("nope"))))

        w.identity.state.value = SessionState.Unauthenticated
        assertEquals(TargetResolution.RequiresSignIn, w.resolver.resolve(target))
        assertEquals(TargetResolution.RequiresSignIn, w.resolver.resolve(NotificationTarget.OpenSession))
    }

    // ---- safety (docs/adr/0022) -----------------------------------------------------------

    private val hour = java.time.Duration.ofHours(1)

    @Test
    fun `someone asking my circle for help reaches me urgently on the safety channel, with an alert target and no names`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        val alert = w.safetyService.requestHelp(sara, c.id).getOrNull()!!
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.HelpRequested(alert.id), n.event.kind)
        assertEquals(EventPriority.Urgent, n.event.priority)
        assertEquals(NotificationChannelKind.Safety, n.channel)
        assertEquals(NotificationTarget.OpenSafetyAlert(alert.id), n.target)
        assertEquals("Someone asked for help", n.title)
        assertEquals("A safety alert needs your attention", n.publicText)
        assertEquals("safety:${c.id.value}", n.groupKey)
        assertTrue(!n.text.contains("acct_") && !n.text.contains(alert.id.value))
    }

    @Test
    fun `my own check-in tells me nothing, its miss tells me once and my circle urgently, my confirmation resolves it`() = world { w ->
        val c = w.familyOwnedBy(me, listOf(sara))
        settle(w)
        val s = w.safetyService.start(me, c.id, com.cirava.app.domain.safety.SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertTrue(w.service.inApp.value.isEmpty())

        now = start.plus(hour)
        val alert = w.safetyService.evaluateDeadlines().single()
        advanceUntilIdle()
        val mine = w.delivery.shown.single()
        assertEquals(EventKind.CheckInMissed(alert.id), mine.event.kind)
        assertEquals(EventPriority.Important, mine.event.priority)
        assertEquals(NotificationChannelKind.Safety, mine.channel)
        assertEquals("Your check-in time passed", mine.title)
        assertTrue(mine.text.contains("can't reach Family from this phone yet"))

        // Evaluating again raises nothing new: the miss was recorded once.
        w.safetyService.evaluateDeadlines()
        advanceUntilIdle()
        assertEquals(1, w.delivery.shown.size)

        // Now as Sara (the audience) on this device, the same fact would have been urgent.
        w.identity.state.value = SessionState.Authenticated(w.session.copy(accountId = sara))
        settle(w)
        val e = com.cirava.app.domain.event.SafetyEventAdapter(w.repo).forRecipient(w.safety.appended.last(), sara)!!
        assertEquals(EventPriority.Urgent, e.priority)
        w.service.evaluate(e)
        assertEquals(NotificationTarget.OpenSafetyAlert(alert.id), w.delivery.shown.single().target)
        assertEquals(TargetResolution.Navigate(NotificationTarget.OpenSafetyAlert(alert.id)), w.resolver.resolve(NotificationTarget.OpenSafetyAlert(alert.id)))

        // Back as me: confirming resolves the alert and tells the audience, not me.
        w.identity.state.value = SessionState.Authenticated(w.session)
        settle(w)
        val result = w.safetyService.confirmOkay(me).getOrNull()!!
        assertTrue(result is com.cirava.app.domain.safety.service.OkayResult.AlertResolved)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(com.cirava.app.domain.safety.SafetySessionState.Missed, w.safety.getSession(s.id)!!.state)
    }

    @Test
    fun `an acknowledgement reaches the subject, routine safety activity obeys the switch, an alert crosses quiet hours`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        w.prefs.state.value = NotificationPreferences(safetyEnabled = false)
        w.safetyService.start(sara, c.id, com.cirava.app.domain.safety.SafetySessionKind.CheckIn, null, hour)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), w.service.recentDecisions.value.first().decision)

        w.prefs.state.value = NotificationPreferences(quiet = QuietPeriod(enabled = true, days = java.time.DayOfWeek.entries.toSet(), start = java.time.LocalTime.of(0, 0), end = java.time.LocalTime.of(23, 59)))
        val alert = w.safetyService.requestHelp(sara, c.id).getOrNull()!!
        advanceUntilIdle()
        assertEquals(NotificationDecision.DeliverNow("safety:${c.id.value}", DecisionReason.Urgent), w.service.recentDecisions.value.first().decision)
        assertEquals(1, w.delivery.shown.size)

        // I acknowledge; Sara (the subject) is the one told — not me, and not on this device as me.
        settle(w)
        w.safetyService.acknowledge(me, alert.id)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        w.identity.state.value = SessionState.Authenticated(w.session.copy(accountId = sara))
        val e = com.cirava.app.domain.event.SafetyEventAdapter(w.repo).forRecipient(w.safety.appended.last(), sara)!!
        assertEquals(EventKind.SafetyAlertAcknowledged(alert.id), e.kind)
        assertEquals(me, e.actor)
    }

    @Test
    fun `a tapped alert target is re-authorized now - removal and sign-out both close it`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        val alert = w.safetyService.requestHelp(sara, c.id).getOrNull()!!
        val target = NotificationTarget.OpenSafetyAlert(alert.id)
        assertEquals(TargetResolution.Navigate(target), w.resolver.resolve(target))
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(NotificationTarget.OpenSafetyAlert(com.cirava.app.domain.safety.SafetyAlertId("nope"))))
        assertEquals(TargetResolution.Navigate(NotificationTarget.OpenSafety), w.resolver.resolve(NotificationTarget.OpenSafety))

        w.members.remove(sara, c.id, me)
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(target))

        w.identity.state.value = SessionState.Unauthenticated
        assertEquals(TargetResolution.RequiresSignIn, w.resolver.resolve(target))
    }
}
