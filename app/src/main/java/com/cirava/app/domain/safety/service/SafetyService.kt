package com.cirava.app.domain.safety.service

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Resource
import com.cirava.app.domain.safety.Acknowledgement
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetyAlertTransitions
import com.cirava.app.domain.safety.SafetyError
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetyOutcome
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionPolicy
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetySyncGateway
import com.cirava.app.domain.safety.SafetySessionTransitions
import com.cirava.app.domain.safety.SafetyStorageException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every safety mutation, each starting with an authorization decision and ending
 * with an audit event. Deadlines are *evaluated*, never scheduled: [evaluateDeadlines]
 * runs under the same lock before any read the screens make, when the app comes to
 * the foreground, and from the foreground ticker — so a deadline that passed while
 * the app was closed is found at the next eligible moment and recorded with the real
 * gap (docs/adr/0020). Nothing here reaches another phone: audience deliveries are
 * [DeliveryStatus.AwaitingRemoteCapability] until a `SafetySyncGateway` exists
 * (docs/adr/0021).
 */
@Singleton
class SafetyService @Inject constructor(
    private val repository: SafetyRepository,
    private val circles: CircleRepository,
    private val authorization: CircleAuthorization,
    private val foreground: AppForegroundState,
    /**
     * The server, where one exists (docs/adr/0045). Empty on a build with no backend, and then every
     * audience delivery stays [DeliveryStatus.AwaitingRemoteCapability] and every surface says so —
     * this service never simulates the other side.
     */
    private val gateway: java.util.Optional<SafetySyncGateway>,
    private val clock: Clock,
    private val scope: CoroutineScope
) {
    private val mutex = Mutex()
    private var started = false

    /**
     * Whether an alert can actually reach somebody else's phone (docs/adr/0045).
     *
     * The surfaces need this because they used to say "Cirava can't yet deliver them to anyone else's
     * phone" as a fixed sentence — exactly true while this boundary was unbound, and a lie the moment
     * it was filled in. Understating what happened is as dishonest as overstating it: a person told
     * nobody had been reached might not call the one they should have.
     */
    val remoteDeliveryAvailable: Boolean get() = gateway.isPresent

    /** Idempotent. Evaluates deadlines whenever the app returns to the foreground (and once now if it already is). */
    fun start() {
        if (started) return
        started = true
        scope.launch { foreground.isForeground.collect { if (it) evaluateDeadlines() } }
    }

    suspend fun start(
        actor: AccountId,
        audience: CircleId,
        kind: SafetySessionKind,
        note: String?,
        duration: Duration
    ): SafetyOutcome<SafetySession> = mutex.withLock {
        val trimmedNote = note?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedNote != null && trimmedNote.length > SafetySession.MAX_NOTE_LENGTH) return SafetyOutcome.Err(SafetyError.InvalidInput("That note is too long"))
        if (duration < SafetySession.MIN_DURATION || duration > SafetySession.MAX_DURATION) {
            return SafetyOutcome.Err(SafetyError.InvalidInput("Choose between 5 minutes and 24 hours"))
        }
        authorize(actor, Action.StartSafetySession, Resource.SafetyResource(audience, actor)).let { if (it is SafetyOutcome.Err) return it }
        val now = clock.instant()
        reconcileLocked(now)
        val sessions = storage { repository.getSessions() }.let { if (it is SafetyOutcome.Err) return it; it.getOrThrow() }
        if (sessions.any { it.subject == actor && it.state == SafetySessionState.Active }) return SafetyOutcome.Err(SafetyError.SessionAlreadyActive)

        val session = SafetySession(
            id = SafetySessionId(UUID.randomUUID().toString()),
            subject = actor,
            audience = audience,
            kind = kind,
            note = trimmedNote,
            createdAt = now,
            expectedUntil = now.plus(duration)
        )
        storage { repository.saveSession(session) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(SafetyEvent.SessionStarted(actor, audience, now, session.id))
        // Local first, then the server. In that order deliberately: a check-in that was written here
        // is a check-in, whatever the network did next, and the person is not left with nothing
        // because a request failed. The server then lets the audience see it — and lets the *server*
        // notice a missed deadline, which until now only this phone could, so a flat battery meant
        // nobody was told at all (docs/adr/0045).
        gateway.orElse(null)?.let { remote -> runCatching { remote.publishSession(session) } }
        SafetyOutcome.Ok(session)
    }

    suspend fun complete(actor: AccountId, sessionId: SafetySessionId): SafetyOutcome<SafetySession> = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val session = repository.getSession(sessionId) ?: return SafetyOutcome.Err(SafetyError.SessionNotFound)
        endSessionLocked(actor, session, SafetySessionState.Completed, now)
    }

    suspend fun cancel(actor: AccountId, sessionId: SafetySessionId): SafetyOutcome<SafetySession> = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val session = repository.getSession(sessionId) ?: return SafetyOutcome.Err(SafetyError.SessionNotFound)
        endSessionLocked(actor, session, SafetySessionState.Cancelled, now)
    }

    /**
     * Records "help requested" for the audience circle. Idempotent: a second request
     * while one is open returns the open alert rather than raising another.
     */
    suspend fun requestHelp(actor: AccountId, audience: CircleId): SafetyOutcome<SafetyAlert> = mutex.withLock {
        val context = when (val auth = authorize(actor, Action.StartSafetySession, Resource.SafetyResource(audience, actor))) {
            is SafetyOutcome.Ok -> auth.value
            is SafetyOutcome.Err -> return auth
        }
        val now = clock.instant()
        val alerts = storage { repository.getAlerts() }.let { if (it is SafetyOutcome.Err) return it; it.getOrThrow() }
        alerts.firstOrNull { it.subject == actor && it.audience == audience && it.cause == SafetyAlertCause.HelpRequested && !it.state.isTerminal }
            ?.let { return SafetyOutcome.Ok(it) }
        val alert = SafetyAlert(
            id = SafetyAlertId(UUID.randomUUID().toString()),
            subject = actor,
            audience = audience,
            cause = SafetyAlertCause.HelpRequested,
            createdAt = now,
            deliveries = audienceDeliveries(context.circle!!.id, actor)
        )
        storage { repository.saveAlert(alert) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(SafetyEvent.HelpRequested(actor, audience, now, alert.id))
        // The server is asked to carry it, and its answer per person is the only source of a delivery
        // status. Unreachable leaves everybody at AwaitingRemoteCapability, which is what "nothing has
        // been attempted" honestly looks like - telling somebody their family has been alerted when
        // nothing left the phone is the worst outcome this feature has (docs/adr/0045).
        val carried = gateway.orElse(null)?.let { remote ->
            runCatching { remote.publish(alert, alert.deliveries.keys) }.getOrNull()
        }
        val published = carried?.let { alert.copy(deliveries = alert.deliveries + it) } ?: alert
        if (published !== alert) storage { repository.saveAlert(published) }
        SafetyOutcome.Ok(published)
    }

    /** An audience member says "I've seen this". Repeating it changes nothing and raises no event. */
    suspend fun acknowledge(actor: AccountId, alertId: SafetyAlertId): SafetyOutcome<SafetyAlert> = mutex.withLock {
        val alert = repository.getAlert(alertId) ?: return SafetyOutcome.Err(SafetyError.AlertNotFound)
        authorize(actor, Action.AcknowledgeSafetyAlert, Resource.SafetyResource(alert.audience, alert.subject)).let { if (it is SafetyOutcome.Err) return it }
        if (alert.acknowledgedBy(actor)) return SafetyOutcome.Ok(alert)
        if (!SafetyAlertTransitions.canTransition(alert.state, SafetyAlertState.Acknowledged)) {
            return SafetyOutcome.Err(SafetyError.InvalidAlertTransition(alert.state, SafetyAlertState.Acknowledged))
        }
        val now = clock.instant()
        val updated = alert.copy(
            state = SafetyAlertState.Acknowledged,
            acknowledgements = alert.acknowledgements + Acknowledgement(actor, now),
            deliveries = alert.deliveries + (actor to DeliveryStatus.Acknowledged)
        )
        storage { repository.saveAlert(updated) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(SafetyEvent.AlertAcknowledged(alert.subject, alert.audience, now, alert.id, actor))
        // Told to the server so it reaches the *subject*, which is the whole point of acknowledging:
        // somebody worried about them learns that a person has looked (docs/adr/0045).
        gateway.orElse(null)?.let { remote -> runCatching { remote.acknowledge(alert.id) } }
        SafetyOutcome.Ok(updated)
    }

    suspend fun resolve(actor: AccountId, alertId: SafetyAlertId, resolution: SafetyAlertResolution): SafetyOutcome<SafetyAlert> = mutex.withLock {
        val alert = repository.getAlert(alertId) ?: return SafetyOutcome.Err(SafetyError.AlertNotFound)
        resolveLocked(actor, alert, resolution, clock.instant())
    }

    /**
     * Finds every running session whose deadline has passed, records the miss and
     * raises its alert — once per session, whatever the interval since it was due.
     * Returns the alerts raised by this call.
     */
    suspend fun evaluateDeadlines(now: Instant = clock.instant()): List<SafetyAlert> = mutex.withLock { reconcileLocked(now) }

    /** Everything about [account]: their own sessions and alerts, and the alerts they may see as audience. */
    suspend fun visibleTo(account: AccountId): SafetyView {
        val now = clock.instant()
        mutex.withLock { reconcileLocked(now) }
        val sessions = repository.getSessions().filter { it.subject == account }
        val alerts = repository.getAlerts().filter { alert ->
            alert.subject == account ||
                authorization.authorize(account, Action.ViewSafety, Resource.SafetyResource(alert.audience, alert.subject)).isOk
        }
        return SafetyView(sessions.sortedByDescending { it.createdAt }, alerts.sortedByDescending { it.createdAt }, now)
    }

    /** One alert, re-authorized now. Null when it does not exist or may not be seen. */
    suspend fun alertVisibleTo(account: AccountId, alertId: SafetyAlertId): SafetyAlert? {
        val alert = repository.getAlert(alertId) ?: return null
        return alert.takeIf { authorization.authorize(account, Action.ViewSafety, Resource.SafetyResource(it.audience, it.subject)).isOk }
    }

    /**
     * Records every passed deadline — the Missed session and its alert in **one write**, so
     * the store never holds one without the other — and repairs any Missed session that
     * has no alert (a record written by an older build, or restored from elsewhere) by
     * raising it now. Idempotent: an alert is looked up before it is created, and a write
     * that fails leaves the session Active so the next evaluation tries again; nothing is
     * announced that was not recorded (ADR 0020, 0021).
     */
    private suspend fun reconcileLocked(now: Instant): List<SafetyAlert> {
        val sessions = runCatching { repository.getSessions() }.getOrElse { return emptyList() }
        val due = sessions.filter { SafetySessionPolicy.isPastDeadline(it, now) }
        val existing = runCatching { repository.getAlerts() }.getOrElse { return emptyList() }
        fun alertFor(session: SafetySession) = existing.firstOrNull { (it.cause as? SafetyAlertCause.MissedCheckIn)?.sessionId == session.id }
        val orphaned = sessions.filter { it.state == SafetySessionState.Missed && alertFor(it) == null }
        if (due.isEmpty() && orphaned.isEmpty()) return emptyList()

        val raised = mutableListOf<SafetyAlert>()
        for (session in due) {
            val missed = session.copy(state = SafetySessionState.Missed, endedAt = session.expectedUntil, missedObservedAt = now)
            val previous = alertFor(session)
            val alert = previous ?: newMissAlert(session, now)
            try {
                if (previous == null) repository.saveSessionAndAlert(missed, alert) else repository.saveSession(missed)
            } catch (_: SafetyStorageException) {
                // Nothing recorded, nothing announced; the session stays Active and is retried next time.
                continue
            }
            raised += alert
            repository.appendEvent(SafetyEvent.SessionMissed(session.subject, session.audience, now, session.id, alert.id, session.expectedUntil))
        }
        for (session in orphaned) {
            val alert = newMissAlert(session, now)
            try {
                repository.saveAlert(alert)
            } catch (_: SafetyStorageException) {
                continue
            }
            raised += alert
            repository.appendEvent(SafetyEvent.SessionMissed(session.subject, session.audience, now, session.id, alert.id, session.expectedUntil))
        }
        return raised
    }

    private suspend fun newMissAlert(session: SafetySession, now: Instant) = SafetyAlert(
        id = SafetyAlertId(UUID.randomUUID().toString()),
        subject = session.subject,
        audience = session.audience,
        cause = SafetyAlertCause.MissedCheckIn(session.id),
        createdAt = now,
        deliveries = audienceDeliveries(session.audience, session.subject)
    )

    private suspend fun endSessionLocked(actor: AccountId, session: SafetySession, to: SafetySessionState, now: Instant): SafetyOutcome<SafetySession> {
        val action = if (to == SafetySessionState.Completed) Action.CompleteSafetySession else Action.CancelSafetySession
        authorize(actor, action, Resource.SafetyResource(session.audience, session.subject)).let { if (it is SafetyOutcome.Err) return it }
        if (!SafetySessionTransitions.canTransition(session.state, to)) return SafetyOutcome.Err(SafetyError.InvalidSessionTransition(session.state, to))
        val ended = session.copy(state = to, endedAt = now)
        storage { repository.saveSession(ended) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(
            if (to == SafetySessionState.Completed) SafetyEvent.SessionCompleted(session.subject, session.audience, now, session.id)
            else SafetyEvent.SessionCancelled(session.subject, session.audience, now, session.id)
        )
        gateway.orElse(null)?.let { remote -> runCatching { remote.publishSessionEnd(ended) } }
        return SafetyOutcome.Ok(ended)
    }

    private suspend fun resolveLocked(actor: AccountId, alert: SafetyAlert, resolution: SafetyAlertResolution, now: Instant): SafetyOutcome<SafetyAlert> {
        authorize(actor, Action.ResolveSafetyAlert, Resource.SafetyResource(alert.audience, alert.subject)).let { if (it is SafetyOutcome.Err) return it }
        if (!SafetyAlertTransitions.canTransition(alert.state, SafetyAlertState.Resolved)) {
            return SafetyOutcome.Err(SafetyError.InvalidAlertTransition(alert.state, SafetyAlertState.Resolved))
        }
        val resolved = alert.copy(state = SafetyAlertState.Resolved, resolvedAt = now, resolution = resolution)
        storage { repository.saveAlert(resolved) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(SafetyEvent.AlertResolved(alert.subject, alert.audience, now, alert.id, resolution))
        gateway.orElse(null)?.let { remote -> runCatching { remote.resolve(alert.id, resolution) } }
        return SafetyOutcome.Ok(resolved)
    }

    /** Who is waited on at creation: the audience circle's active members, minus the subject. No phone is reached. */
    private suspend fun audienceDeliveries(circleId: CircleId, subject: AccountId): Map<AccountId, DeliveryStatus> =
        circles.getMemberships(circleId)
            .filter { it.state == MembershipState.Active && it.accountId != subject }
            .associate { it.accountId to DeliveryStatus.AwaitingRemoteCapability }

    private suspend fun authorize(actor: AccountId, action: Action, resource: Resource): SafetyOutcome<AuthorizationContext> =
        when (val outcome = authorization.authorize(actor, action, resource)) {
            is CircleOutcome.Ok -> SafetyOutcome.Ok(outcome.value)
            is CircleOutcome.Err -> SafetyOutcome.Err(
                when (val e = outcome.error) {
                    is CircleError.Denied -> SafetyError.Denied(e.reason)
                    CircleError.CircleNotFound -> SafetyError.CircleNotFound
                    else -> SafetyError.InvalidInput("Not allowed")
                }
            )
        }

    private inline fun <T> storage(block: () -> T): SafetyOutcome<T> = try {
        SafetyOutcome.Ok(block())
    } catch (_: SafetyStorageException) {
        SafetyOutcome.Err(SafetyError.StorageUnavailable)
    }

    private fun <T> SafetyOutcome<T>.getOrThrow(): T = (this as SafetyOutcome.Ok).value
}

/** A read of the safety state for one person, at [now]. Ordered newest first. */
data class SafetyView(
    val sessions: List<SafetySession>,
    val alerts: List<SafetyAlert>,
    val now: Instant
) {
    val activeSession: SafetySession? get() = sessions.firstOrNull { it.state == SafetySessionState.Active }
    val openAlerts: List<SafetyAlert> get() = alerts.filter { !it.state.isTerminal }
}
