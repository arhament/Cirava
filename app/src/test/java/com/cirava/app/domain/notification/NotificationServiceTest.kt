package com.cirava.app.domain.notification

import com.cirava.app.testing.en
import com.cirava.app.core.text.UiText
import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.safety.getOrNull
import com.cirava.app.domain.driving.getOrNull
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.event.CircleEventAdapter
import com.cirava.app.domain.event.DrivingEventAdapter
import com.cirava.app.domain.event.MessagingEventAdapter
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.getOrNull
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.RemoteChange
import com.cirava.app.domain.messaging.RetryPolicy
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.testing.MemoryMessagingRepository
import com.cirava.app.domain.event.SafetyEventAdapter
import com.cirava.app.domain.driving.DrivingAbandonPolicy
import com.cirava.app.domain.driving.DrivingEvidencePolicy
import com.cirava.app.domain.driving.MovementPolicy
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.location.CollectionMode
import com.cirava.app.domain.location.EnginePhase
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPermissionStatus
import com.cirava.app.domain.location.LocationRepository
import com.cirava.app.domain.location.LocationSystemStatus
import com.cirava.app.domain.location.LocationTelemetry
import com.cirava.app.domain.location.OwnLocationState
import com.cirava.app.testing.FakeInteractionSource
import com.cirava.app.testing.MemoryDrivingRepository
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
    /** The phone's zone, read by the service at every decision — a test moves it like a traveller would. */
    private var zone: ZoneId = ZoneOffset.UTC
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
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() { state.value = SessionState.Unauthenticated }
    }

    private class RecordingDelivery : NotificationDelivery {
        val shown = mutableListOf<Notification>()
        val summaries = mutableListOf<Pair<String, Int>>()
        var channelsEnsured = 0
        override fun permission() = NotificationPermissionStatus.Granted
        override fun ensureChannels() { channelsEnsured += 1 }
        override fun show(notification: Notification, groupCount: Int, groupSummary: UiText?) { shown += notification }
        override fun showGroupSummaryOnly(groupKey: String, channel: NotificationChannelKind, groupCount: Int, groupSummary: UiText, target: NotificationTarget) {
            summaries += groupKey to groupCount
        }
    }

    private class FakeLocation : LocationRepository {
        private val flow = MutableStateFlow(
            OwnLocationState(CollectionMode.Idle, LocationSystemStatus(LocationPermissionStatus.Precise, true, false, false), EnginePhase.Idle, null, false, LocationTelemetry.Snapshot.Empty)
        )
        override val state: StateFlow<OwnLocationState> = flow
        override fun setMode(mode: CollectionMode) {}
        override fun refreshSystemStatus() {}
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
        val safetyService = SafetyService(safety, repo, authz, foreground, java.util.Optional.empty(), clock, scope)
        val driving = MemoryDrivingRepository()
        val drivingService = DrivingService(
            driving, repo, FakeLocation(), FakeInteractionSource(), foreground,
            FreshnessPolicy.InitialDefaults, MovementPolicy.InitialDefaults, DrivingEvidencePolicy.InitialDefaults, DrivingAbandonPolicy.InitialDefaults, clock, scope
        ).also { it.start() }
        val messaging = MemoryMessagingRepository()
        val messagingService = MessagingService(
            messaging, repo, identity, java.util.Optional.empty(), java.util.Optional.empty(),
            MessagePolicy.InitialDefaults, RetryPolicy.InitialDefaults, clock, scope
        ).also { it.start() }
        val service = NotificationService(
            identity, repo, CircleEventAdapter(repo), safety, SafetyEventAdapter(repo), driving, DrivingEventAdapter(drivingService),
            messaging, MessagingEventAdapter(messagingService), messagingService, prefs, delivery, foreground, clock, ZoneSource { zone }, scope
        ).also { it.start() }
        val resolver = NotificationTargetResolver(identity, authz, safety, messagingService)

        private var remoteSeq = 100L

        /** A message from someone else's phone, as the backend would hand it to mine. */
        suspend fun receive(conversation: ConversationId, sender: AccountId, body: String): MessageId {
            val id = MessageId("rm${remoteSeq}")
            messagingService.ingest(RemoteBatch(listOf(RemoteChange.NewMessage(conversation, remoteSeq++, now, id, OperationId("op-${id.value}"), sender, body)), null))
            return id
        }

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
        assertEquals("You're invited", n.title.en())
        assertEquals("Someone invited you to join Family.", n.text.en())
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
        assertEquals("You're invited", w.service.inApp.value.single().title.en())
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
        // The summary counts what the budget window holds — five delivered plus this one — not a lifetime total.
        assertEquals(6, w.delivery.summaries.single().second)

        // A new window two hours later starts the count again instead of carrying twelve.
        settle(w)
        now = now.plus(java.time.Duration.ofHours(2))
        repeat(6) { i ->
            val who = AccountId("acct_later_$i")
            val inv = w.invitations.create(sara, c.id, recipient = who).getOrNull()!!
            w.invitations.accept(who, inv.token)
            now = now.plusSeconds(1)
        }
        advanceUntilIdle()
        assertEquals(5, w.delivery.shown.size)
        assertEquals(6, w.delivery.summaries.single().second)
    }

    @Test
    fun `quiet hours follow the phone's zone at the moment of decision, not the zone at start`() = world { w ->
        // 11:00–13:00 daily; it is 12:00 UTC.
        w.prefs.update { it.copy(quiet = QuietPeriod(true, java.time.DayOfWeek.entries.toSet(), java.time.LocalTime.of(11, 0), java.time.LocalTime.of(13, 0))) }
        val c = w.familyOwnedBy(sara)
        w.invitations.create(sara, c.id, recipient = me)
        advanceUntilIdle()
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), w.service.recentDecisions.value.first().decision)
        assertTrue(w.delivery.shown.isEmpty())

        // The person lands five hours east with the process alive: it is 17:00 there, outside quiet hours.
        zone = ZoneId.of("Asia/Karachi")
        val c2 = w.familyOwnedBy(ali)
        w.invitations.create(ali, c2.id, recipient = me)
        advanceUntilIdle()
        // Both the held invitation and the new one are delivered as system notifications.
        assertEquals(2, w.delivery.shown.size)
        assertTrue(w.service.recentDecisions.value.take(2).all { it.decision is NotificationDecision.DeliverNow })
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
        assertEquals("Someone asked for help", n.title.en())
        assertEquals("A safety alert needs your attention", n.publicText.en())
        assertEquals("safety:${c.id.value}", n.groupKey)
        assertTrue(!n.text.en().contains("acct_") && !n.text.en().contains(alert.id.value))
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
        assertEquals("Your check-in time passed", mine.title.en())
        // R15: it said Cirava "can't reach Family from this phone yet" -- false once a backend raises
        // the alert itself. It now sends the person to the alert, which shows who was actually told.
        assertTrue(mine.text.en().contains("see whether Family was told"))
        assertTrue("claims nothing either way about reaching the circle", !mine.text.en().contains("can't reach"))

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
        assertTrue(w.safetyService.resolve(me, alert.id, com.cirava.app.domain.safety.SafetyAlertResolution.ConfirmedOkay).isOk)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(com.cirava.app.domain.safety.SafetySessionState.Missed, w.safety.getSession(s.id)!!.state)
    }

    @Test
    fun `an in-app line asking me to confirm I'm okay goes once I have`() = world { w ->
        // Found on the phone: "Your check-in time passed… confirm you're okay" stayed up after she had.
        val c = w.familyOwnedBy(me, listOf(sara))
        settle(w)
        w.foreground.set(true)
        w.safetyService.start(me, c.id, com.cirava.app.domain.safety.SafetySessionKind.CheckIn, null, hour).getOrNull()!!
        now = start.plus(hour)
        val alert = w.safetyService.evaluateDeadlines().single()
        advanceUntilIdle()
        assertEquals("Your check-in time passed", w.service.inApp.value.single().title.en())

        assertTrue(w.safetyService.resolve(me, alert.id, com.cirava.app.domain.safety.SafetyAlertResolution.ConfirmedOkay).isOk)
        advanceUntilIdle()
        assertTrue("the line is no longer true", w.service.inApp.value.isEmpty())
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

    // ---- driving (docs/adr/0025) ----------------------------------------------------------

    @Test
    fun `driving mode reaches only the circle the person chose to share with - not other circles, not the person, not after revocation`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        // Sara drives without sharing: nothing reaches me.
        val s1 = w.drivingService.startSession(sara).getOrNull()!!
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertTrue(w.service.recentDecisions.value.none { it.event.category == EventCategory.Driving })
        w.drivingService.endSession(sara, s1.id)
        advanceUntilIdle()

        // Sara shares with Family: a start is a routine line, an end is informational.
        assertTrue(w.drivingService.share(sara, family.id).isOk)
        settle(w)
        val s2 = w.drivingService.startSession(sara).getOrNull()!!
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.DrivingStarted(s2.id), n.event.kind)
        assertEquals(EventPriority.Normal, n.event.priority)
        assertEquals(NotificationChannelKind.General, n.channel)
        assertEquals(NotificationTarget.OpenDriving, n.target)
        assertEquals("Someone started driving mode", n.title.en())
        assertEquals("Driving activity in one of your circles", n.publicText.en())
        assertTrue(!n.text.en().contains("acct_") && !n.text.en().contains(s2.id.value) && !n.text.en().contains("min"))
        settle(w)
        w.drivingService.endSession(sara, s2.id)
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertEquals(NotificationDecision.InAppOnly(DecisionReason.Informational), w.service.recentDecisions.value.first().decision)

        // Revoked: silence again. Muted switch: silence too.
        w.drivingService.stopSharing(sara)
        settle(w)
        val s3 = w.drivingService.startSession(sara).getOrNull()!!
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        w.drivingService.endSession(sara, s3.id)
        w.drivingService.share(sara, family.id)
        w.prefs.state.value = NotificationPreferences(drivingEnabled = false)
        settle(w)
        w.drivingService.startSession(sara)
        advanceUntilIdle()
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), w.service.recentDecisions.value.first().decision)

        // The tapped target opens driving whenever signed in, and nothing else.
        assertEquals(TargetResolution.Navigate(NotificationTarget.OpenDriving), w.resolver.resolve(NotificationTarget.OpenDriving))
        w.identity.state.value = SessionState.Unauthenticated
        assertEquals(TargetResolution.RequiresSignIn, w.resolver.resolve(NotificationTarget.OpenDriving))
    }

    // ---- messaging (docs/adr/0030) ---------------------------------------------------------

    @Test
    fun `a message from someone else reaches me once on the general channel with a conversation target, and never its body or sender`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val c = w.messagingService.openCircleConversation(me, family.id).getOrNull()!!
        settle(w)
        val id = w.receive(c.id, sara, "Where are you? Pick me up at 5")
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals(EventKind.MessageReceived(c.id, id), n.event.kind)
        assertEquals(EventPriority.Normal, n.event.priority)
        assertEquals(EventCategory.Messaging, n.event.category)
        assertEquals(NotificationChannelKind.General, n.channel)
        assertEquals(NotificationTarget.OpenConversation(c.id), n.target)
        assertEquals("New message", n.title.en())
        assertEquals("In Family.", n.text.en())
        assertEquals("New Cirava message", n.publicText.en())
        assertEquals("conversation:${c.id.value}", n.groupKey)
        listOf(n.title.en(), n.text.en(), n.publicText.en()).forEach { line ->
            assertTrue(line, !line.contains("acct_") && !line.contains("Pick me up") && !line.contains(id.value))
        }
        // Evaluating the same fact again inside the window is a duplicate, not a second buzz.
        w.service.evaluate(n.event)
        assertEquals(NotificationDecision.Suppress(DecisionReason.Duplicate), w.service.recentDecisions.value.first().decision)
        assertEquals(1, w.delivery.shown.size)
    }

    @Test
    fun `my own messages tell me nothing, and a message I cannot open addresses nobody`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val c = w.messagingService.openCircleConversation(me, family.id).getOrNull()!!
        settle(w)
        assertTrue(w.messagingService.send(me, c.id, "on my way").isOk)
        w.receive(c.id, me, "on my way")
        advanceUntilIdle()
        assertTrue(w.delivery.shown.isEmpty())
        assertTrue(w.service.recentDecisions.value.none { it.event.category == EventCategory.Messaging })

        // Removed from the circle: the backend's next message is refused at the store and the adapter addresses nobody.
        w.members.remove(sara, family.id, me)
        assertEquals(0, w.messagingService.ingest(RemoteBatch(listOf(RemoteChange.NewMessage(c.id, 900, now, MessageId("late"), OperationId("op-late"), sara, "still there?")), null)))
        advanceUntilIdle()
        // The removal itself reached me (important); no message did.
        assertEquals(listOf(EventKind.RemovedFromCircle), w.delivery.shown.map { it.event.kind })
        assertEquals(null, MessagingEventAdapter(w.messagingService).forRecipient(MessagingEvent.MessageReceived(c.id, MessageId("late"), sara, now), me))
        assertEquals(null, MessagingEventAdapter(w.messagingService).forRecipient(MessagingEvent.MessageReceived(c.id, MessageId("late"), sara, now), sara))
    }

    @Test
    fun `a muted conversation, the messages switch, the open screen and quiet hours each hold a message in their own way`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val c = w.messagingService.openCircleConversation(me, family.id).getOrNull()!!
        settle(w)

        // Muted on this phone: suppressed, other categories untouched.
        w.messagingService.setOrganization(me, c.id) { it.copy(muted = true) }
        w.receive(c.id, sara, "one")
        advanceUntilIdle()
        assertEquals(NotificationDecision.Suppress(DecisionReason.ConversationMuted), w.service.recentDecisions.value.first().decision)
        assertTrue(w.delivery.shown.isEmpty())
        w.messagingService.setOrganization(me, c.id) { it.copy(muted = false) }

        // The messages switch off: the category is muted before anything else is asked.
        w.prefs.state.value = NotificationPreferences(messagingEnabled = false)
        w.receive(c.id, sara, "two")
        advanceUntilIdle()
        assertEquals(NotificationDecision.Suppress(DecisionReason.CategoryMuted), w.service.recentDecisions.value.first().decision)
        w.prefs.state.value = NotificationPreferences()

        // Looking at the conversation in the foreground: the screen shows the message itself.
        w.foreground.set(true)
        w.messagingService.setOpenConversation(c.id)
        w.receive(c.id, sara, "three")
        advanceUntilIdle()
        assertEquals(NotificationDecision.Suppress(DecisionReason.ConversationOpen), w.service.recentDecisions.value.first().decision)
        assertTrue(w.service.inApp.value.isEmpty())
        // Another conversation on screen: this one becomes an in-app line like any routine event in the foreground.
        w.messagingService.setOpenConversation(ConversationId("elsewhere"))
        w.receive(c.id, sara, "four")
        advanceUntilIdle()
        assertEquals(NotificationDecision.InAppOnly(DecisionReason.AppInForeground), w.service.recentDecisions.value.first().decision)
        assertEquals(NotificationTarget.OpenConversation(c.id), w.service.inApp.value.single().target)
        // The screen still "open" but the app in the background: the person is not looking; it is delivered.
        w.foreground.set(false)
        w.messagingService.setOpenConversation(c.id)
        w.receive(c.id, sara, "five")
        advanceUntilIdle()
        assertEquals(1, w.delivery.shown.size)
        w.messagingService.setOpenConversation(null)

        // Quiet hours: held, and released when they end.
        settle(w)
        w.prefs.state.value = NotificationPreferences(quiet = QuietPeriod(enabled = true, days = java.time.DayOfWeek.entries.toSet(), start = java.time.LocalTime.of(0, 0), end = java.time.LocalTime.of(23, 59)))
        w.receive(c.id, sara, "six")
        advanceUntilIdle()
        assertEquals(NotificationDecision.Defer(DecisionReason.QuietPeriod), w.service.recentDecisions.value.first().decision)
        assertTrue(w.delivery.shown.isEmpty())
        w.prefs.state.value = NotificationPreferences()
        w.service.flushDeferred()
        assertEquals(listOf(NotificationTarget.OpenConversation(c.id)), w.delivery.shown.map { it.target })
    }

    @Test
    fun `a busy conversation folds into one summary that counts messages, never quotes them`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val c = w.messagingService.openCircleConversation(me, family.id).getOrNull()!!
        settle(w)
        val perWindow = NotificationBudgetPolicy.InitialDefaults.perGroupPerWindow
        repeat(perWindow) { i ->
            now = now.plusSeconds(1)
            w.receive(c.id, sara, "line $i")
        }
        advanceUntilIdle()
        assertEquals(perWindow, w.delivery.shown.size)
        now = now.plusSeconds(1)
        w.receive(c.id, sara, "one too many")
        advanceUntilIdle()
        assertEquals(NotificationDecision.Group("conversation:${c.id.value}", DecisionReason.OverBudget), w.service.recentDecisions.value.first().decision)
        assertEquals(listOf("conversation:${c.id.value}" to perWindow + 1), w.delivery.summaries)
        // The summary line the platform gets: a number and a place.
        assertEquals("6 new messages in Family", NotificationTemplates.conversationSummary(6, "Family").en())
        assertEquals("2 new messages in a conversation", NotificationTemplates.conversationSummary(2, null).en())
    }

    @Test
    fun `a private conversation started with me is a quiet line, its messages name no circle, and the tapped target is re-authorized now`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        val started = w.messagingService.startDirect(me, sara).getOrNull()!!
        advanceUntilIdle()
        assertTrue("my own start tells me nothing", w.delivery.shown.isEmpty() && w.service.inApp.value.isEmpty())
        // The same fact from Sara's side, as her phone's backend event would reach mine: a quiet line.
        val bySara = MessagingEventAdapter(w.messagingService).forRecipient(MessagingEvent.ConversationCreated(started, sara, now), me)!!
        assertEquals(EventKind.ConversationStarted(started.id), bySara.kind)
        assertEquals(EventPriority.Informational, bySara.priority)
        assertEquals(null, bySara.circleId)
        w.service.evaluate(bySara)
        assertEquals(NotificationDecision.InAppOnly(DecisionReason.Informational), w.service.recentDecisions.value.first().decision)
        assertEquals("Someone started a conversation with you", w.service.inApp.value.single().title.en())
        assertEquals("A private conversation.", w.service.inApp.value.single().text.en())

        settle(w)
        w.receive(started.id, sara, "hey")
        advanceUntilIdle()
        val n = w.delivery.shown.single()
        assertEquals("In a private conversation.", n.text.en())
        assertEquals(null, n.event.circleId)

        // Tapping: allowed now; not after the relationship ends; sign-in first when signed out.
        val target = NotificationTarget.OpenConversation(started.id)
        assertEquals(TargetResolution.Navigate(target), w.resolver.resolve(target))
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(NotificationTarget.OpenConversation(ConversationId("nope"))))
        w.members.remove(sara, family.id, me)
        assertEquals(TargetResolution.Unavailable, w.resolver.resolve(target))
        w.identity.state.value = SessionState.Unauthenticated
        assertEquals(TargetResolution.RequiresSignIn, w.resolver.resolve(target))
    }

    @Test
    fun `an expired session unbinds the store - nothing the backend sends is stored or announced`() = world { w ->
        val family = w.familyOwnedBy(sara, listOf(me))
        val c = w.messagingService.openCircleConversation(me, family.id).getOrNull()!!
        settle(w)
        w.identity.state.value = SessionState.Expired(w.session)
        advanceUntilIdle()
        w.delivery.shown.clear()
        assertEquals(0, w.messagingService.ingest(RemoteBatch(listOf(RemoteChange.NewMessage(c.id, 901, now, MessageId("x"), OperationId("op-x"), sara, "hello?")), null)))
        advanceUntilIdle()
        assertTrue(w.delivery.shown.none { it.event.category == EventCategory.Messaging })
        assertTrue(w.messaging.appended.none { it is MessagingEvent.MessageReceived })
    }

    // ---- the banner ----------------------------------------------------------------------

    @Test
    fun `a request for help is never hidden behind routine lines, and the newest come first`() {
        fun line(id: String, urgent: Boolean = false) = InAppMessage(id, UiText.Raw(id), UiText.Raw(id), NotificationTarget.OpenSafety, urgent = urgent)
        val held = listOf(line("help", urgent = true), line("a"), line("b"), line("c"), line("d"))
        assertEquals(listOf("help", "d", "c"), InAppMessage.shown(held, 3).map { it.id })
        val later = listOf(line("a"), line("b"), line("c"), line("help", urgent = true))
        assertEquals(listOf("help", "c", "b"), InAppMessage.shown(later, 3).map { it.id })
        assertEquals(listOf("a"), InAppMessage.shown(listOf(line("a")), 3).map { it.id })
    }

    @Test
    fun `opening a conversation takes its lines away and leaves the others`() = world { w ->
        w.foreground.set(true)
        val c = w.familyOwnedBy(sara, listOf(me, ali))
        val one = w.messagingService.openCircleConversation(me, c.id)
        advanceUntilIdle()
        val id = one.getOrNull()!!.id
        w.receive(id, sara, "hello")
        advanceUntilIdle()
        assertTrue(w.service.inApp.value.any { it.target == NotificationTarget.OpenConversation(id) })
        val others = w.service.inApp.value.filterNot { it.target == NotificationTarget.OpenConversation(id) }

        w.messagingService.setOpenConversation(id)
        advanceUntilIdle()
        assertEquals(others, w.service.inApp.value)
    }

    @Test
    fun `an emergency contact's line goes when the alert is over, and only that one`() = world { w ->
        w.foreground.set(true)
        fun told(id: String, actor: AccountId) = com.cirava.app.data.safety.ContactAlertSync.eventFor(
            com.cirava.app.domain.safety.ContactAlert(com.cirava.app.domain.safety.SafetyAlertId(id), actor, com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested, now, false), me
        )
        w.service.evaluate(told("a1", sara))
        now = now.plusSeconds(3600)
        w.service.evaluate(told("a2", ali))
        assertEquals(2, w.service.inApp.value.size)
        assertTrue(w.service.inApp.value.all { it.urgent })
        w.service.settle(com.cirava.app.domain.safety.SafetyAlertId("a1"))
        assertEquals(listOf("a2"), w.service.inApp.value.map { it.actOnAlert?.value })
    }

    // ---- one alert, two ways of hearing it ------------------------------------------------

    private fun circleHelp(alert: String, circle: com.cirava.app.domain.circle.CircleId) = com.cirava.app.domain.event.CiravaEvent(
        com.cirava.app.domain.event.EventId("circle-$alert"), now, EventCategory.Safety, EventPriority.Urgent, me, sara, circle,
        EventKind.HelpRequested(com.cirava.app.domain.safety.SafetyAlertId(alert))
    )

    private fun contactHelp(alert: String) = com.cirava.app.data.safety.ContactAlertSync.eventFor(
        com.cirava.app.domain.safety.ContactAlert(com.cirava.app.domain.safety.SafetyAlertId(alert), sara, com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested, now, false), me
    )

    @Test
    fun `somebody in the circle who is also the contact hears once when the circle is first`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        w.service.evaluate(circleHelp("a1", c.id))
        w.service.evaluate(contactHelp("a1"))
        assertEquals(listOf(EventKind.HelpRequested::class), w.delivery.shown.map { it.event.kind::class })
        assertEquals(NotificationDecision.Suppress(DecisionReason.Duplicate), w.service.recentDecisions.value.first().decision)
        // A different alert from the same person is news.
        w.service.evaluate(contactHelp("a2"))
        assertEquals(2, w.delivery.shown.size)
    }

    @Test
    fun `when the contact's version comes first the circle's replaces it, in the tray and in the app`() = world { w ->
        val c = w.familyOwnedBy(sara, listOf(me))
        settle(w)
        w.service.evaluate(contactHelp("a1"))
        w.service.evaluate(circleHelp("a1", c.id))
        // Two posts into one tray place: the second replaces the first, and alerts only once.
        assertEquals(listOf("alert:a1", "alert:a1"), w.delivery.shown.map { it.event.trayKey })

        w.foreground.set(true)
        w.service.evaluate(contactHelp("b1"))
        assertEquals(listOf(NotificationTarget.OpenEmergencyContacts), w.service.inApp.value.map { it.target })
        w.service.evaluate(circleHelp("b1", c.id))
        assertEquals(listOf(NotificationTarget.OpenSafetyAlert(com.cirava.app.domain.safety.SafetyAlertId("b1"))), w.service.inApp.value.map { it.target })
    }

    @Test
    fun `an emergency contact outside the circle is still told`() = world { w ->
        w.service.evaluate(contactHelp("a1"))
        assertEquals(listOf("alert:a1"), w.delivery.shown.map { it.event.trayKey })
    }
}
