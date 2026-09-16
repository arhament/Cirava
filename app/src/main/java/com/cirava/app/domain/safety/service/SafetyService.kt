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

/** What "I'm okay" did: finished a running session, or resolved the alert its miss had raised. */
sealed interface OkayResult {
    data class SessionCompleted(val session: SafetySession) : OkayResult
    data class AlertResolved(val alert: SafetyAlert) : OkayResult
}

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
    private val clock: Clock,
    private val scope: CoroutineScope
) {
    private val mutex = Mutex()
    private var started = false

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
        SafetyOutcome.Ok(session)
    }

    /** "I'm okay" — the one action the subject reaches for, whatever state they are in. */
    suspend fun confirmOkay(actor: AccountId): SafetyOutcome<OkayResult> = mutex.withLock {
        val now = clock.instant()
        reconcileLocked(now)
        val sessions = storage { repository.getSessions() }.let { if (it is SafetyOutcome.Err) return it; it.getOrThrow() }
        sessions.firstOrNull { it.subject == actor && it.state == SafetySessionState.Active }?.let { active ->
            return endSessionLocked(actor, active, SafetySessionState.Completed, now).map { OkayResult.SessionCompleted(it) }
        }
        val alerts = storage { repository.getAlerts() }.let { if (it is SafetyOutcome.Err) return it; it.getOrThrow() }
        val open = alerts.filter { it.subject == actor && !it.state.isTerminal }.minByOrNull { it.createdAt }
            ?: return SafetyOutcome.Err(SafetyError.SessionNotFound)
        resolveLocked(actor, open, SafetyAlertResolution.ConfirmedOkay, now).map { OkayResult.AlertResolved(it) }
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
            deliveries = audienceDeliveries(context.circle.id, actor)
        )
        storage { repository.saveAlert(alert) }.let { if (it is SafetyOutcome.Err) return it }
        repository.appendEvent(SafetyEvent.HelpRequested(actor, audience, now, alert.id))
        SafetyOutcome.Ok(alert)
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

    private suspend fun reconcileLocked(now: Instant): List<SafetyAlert> {
        val due = runCatching { repository.getSessions() }.getOrElse { return emptyList() }
            .filter { SafetySessionPolicy.isPastDeadline(it, now) }
        if (due.isEmpty()) return emptyList()
        val existing = runCatching { repository.getAlerts() }.getOrElse { return emptyList() }
        val raised = mutableListOf<SafetyAlert>()
        for (session in due) {
            val missed = session.copy(state = SafetySessionState.Missed, endedAt = session.expectedUntil, missedObservedAt = now)
            val previous = existing.firstOrNull { (it.cause as? SafetyAlertCause.MissedCheckIn)?.sessionId == session.id }
            val alert = previous ?: SafetyAlert(
                id = SafetyAlertId(UUID.randomUUID().toString()),
                subject = session.subject,
                audience = session.audience,
                cause = SafetyAlertCause.MissedCheckIn(session.id),
                createdAt = now,
                deliveries = audienceDeliveries(session.audience, session.subject)
            )
            try {
                repository.saveSession(missed)
                if (previous == null) repository.saveAlert(alert)
            } catch (_: SafetyStorageException) {
                // Nothing recorded, nothing announced: the store's own status says why.
                continue
            }
            raised += alert
            repository.appendEvent(SafetyEvent.SessionMissed(session.subject, session.audience, now, session.id, alert.id, session.expectedUntil))
        }
        return raised
    }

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

    private inline fun <T, R> SafetyOutcome<T>.map(f: (T) -> R): SafetyOutcome<R> = when (this) {
        is SafetyOutcome.Ok -> SafetyOutcome.Ok(f(value))
        is SafetyOutcome.Err -> this
    }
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
