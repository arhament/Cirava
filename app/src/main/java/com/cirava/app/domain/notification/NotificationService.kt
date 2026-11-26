package com.cirava.app.domain.notification

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.CircleEvent
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.event.CircleEventAdapter
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.event.DrivingEventAdapter
import com.cirava.app.domain.event.MessagingEventAdapter
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.event.SafetyEventAdapter
import com.cirava.app.domain.event.SessionEndReason
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.safety.SafetyEvent
import com.cirava.app.domain.safety.SafetyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.time.toJavaDuration
import javax.inject.Inject
import javax.inject.Singleton

/** Whether the app has a visible activity. Written by the activity; read by policy. */
@Singleton
class AppForegroundState @Inject constructor() {
    private val mutable = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = mutable.asStateFlow()
    fun set(foreground: Boolean) { mutable.value = foreground }
}

/** A line shown inside the app instead of, or as well as, a system notification. */
data class InAppMessage(
    val id: String,
    val title: UiText,
    val text: UiText,
    val target: NotificationTarget,
    /**
     * The alert this line asks somebody to act on ("confirm you're okay", "try to reach them"). Once
     * that alert is resolved the line is no longer true, and it goes (found on the phone 2026-10-31:
     * "Your check-in time passed… confirm you're okay" stayed up after she had).
     */
    val actOnAlert: com.cirava.app.domain.safety.SafetyAlertId? = null,
    /** Somebody needs help now. Shown first and in its own colour. */
    val urgent: Boolean = false
) {
    companion object {
        /**
         * What the banner shows of [held], which is oldest first: urgent lines before any other, then the
         * newest. It used to show the three oldest, so three routine updates hid a request for help.
         */
        fun shown(held: List<InAppMessage>, limit: Int): List<InAppMessage> = held.asReversed().sortedByDescending { it.urgent }.take(limit)
    }
}

/** One decision, kept for diagnostics: reason codes and identifiers only. */
data class DecisionRecord(val event: CiravaEvent, val decision: NotificationDecision, val at: Instant)

/**
 * Event → policy → delivery, for this device's signed-in person.
 *
 * Sources: the circle, safety and driving repositories' event streams (already authorized by
 * the services that produced them) and the identity repository's session
 * transitions. Nothing is polled; nothing is scheduled; a deferred notification waits in memory for the next
 * evaluation or the app returning to the foreground.
 */
@Singleton
class NotificationService @Inject constructor(
    private val identity: IdentityRepository,
    private val circles: CircleRepository,
    private val adapter: CircleEventAdapter,
    private val safety: SafetyRepository,
    private val safetyAdapter: SafetyEventAdapter,
    private val driving: DrivingRepository,
    private val drivingAdapter: DrivingEventAdapter,
    private val messaging: MessagingRepository,
    private val messagingAdapter: MessagingEventAdapter,
    private val messagingService: MessagingService,
    private val preferences: NotificationPreferencesStore,
    private val delivery: NotificationDelivery,
    private val foreground: AppForegroundState,
    private val clock: Clock,
    private val zone: ZoneSource,
    private val scope: CoroutineScope
) {
    private val ledger = DeliveryLedger()
    private val budget = NotificationBudgetPolicy.InitialDefaults
    private val mutex = Mutex()
    private val deferred = ArrayDeque<CiravaEvent>()

    /**
     * Alerts this phone has already told its person about, and when. Somebody who is both in the circle and the
     * subject's emergency contact is reached both ways; they should hear once. In memory: the two arrive seconds apart.
     */
    private val alertsTold = LinkedHashMap<com.cirava.app.domain.safety.SafetyAlertId, Instant>()

    private val inAppMutable = MutableStateFlow<List<InAppMessage>>(emptyList())
    val inApp: StateFlow<List<InAppMessage>> = inAppMutable.asStateFlow()

    private val recentMutable = MutableStateFlow<List<DecisionRecord>>(emptyList())
    /** The last decisions, newest first, for diagnostics and tests. Never persisted. */
    val recentDecisions: StateFlow<List<DecisionRecord>> = recentMutable.asStateFlow()

    private var started = false
    private var lastSession: SessionState? = null

    /** Idempotent. Called once by the application; tests call it on their own stack. */
    fun start() {
        if (started) return
        started = true
        scope.launch { circles.events.collect { event -> onCircleEvent(event) } }
        scope.launch { safety.events.collect { event -> onSafetyEvent(event) } }
        scope.launch { driving.events.collect { event -> onDrivingEvent(event) } }
        scope.launch { messaging.events.collect { event -> onMessagingEvent(event) } }
        scope.launch { identity.sessionState.collect { state -> onSessionState(state) } }
        // Coming back to the app re-evaluates what quiet hours held: it is shown in-app then.
        scope.launch { foreground.isForeground.collect { if (it) flushDeferred() } }
        // A conversation being read needs no line saying it has something new in it.
        scope.launch {
            messagingService.openConversation.collect { open ->
                if (open != null) inAppMutable.update { list -> list.filterNot { it.target == NotificationTarget.OpenConversation(open) } }
            }
        }
        scope.launch {
            safety.observeAlerts().collect { alerts ->
                val settled = alerts.filter { it.state.isTerminal }.map { it.id }.toSet()
                if (settled.isNotEmpty()) inAppMutable.update { list -> list.filterNot { it.actOnAlert != null && it.actOnAlert in settled } }
            }
        }
    }

    private suspend fun onCircleEvent(event: CircleEvent) {
        val me = subject() ?: return
        val cirava = adapter.forRecipient(event, me) ?: return
        evaluate(cirava)
    }

    private suspend fun onSafetyEvent(event: SafetyEvent) {
        val me = subject() ?: return
        val cirava = safetyAdapter.forRecipient(event, me) ?: return
        evaluate(cirava)
    }

    private suspend fun onDrivingEvent(event: DrivingEvent) {
        val me = subject() ?: return
        val cirava = drivingAdapter.forRecipient(event, me) ?: return
        evaluate(cirava)
    }

    private suspend fun onMessagingEvent(event: MessagingEvent) {
        val me = subject() ?: return
        val cirava = messagingAdapter.forRecipient(event, me) ?: return
        evaluate(cirava)
    }

    private suspend fun onSessionState(state: SessionState) {
        val previous = lastSession
        lastSession = state
        val reason = when {
            previous is SessionState.Authenticated && state is SessionState.Expired -> SessionEndReason.Expired
            previous is SessionState.Authenticated && state is SessionState.Revoked -> SessionEndReason.Revoked
            else -> return
        }
        // The person whose session ended is the recipient; the actor is the platform, not them.
        val event = CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = clock.instant(),
            category = EventCategory.Security,
            priority = EventPriority.Important,
            recipient = previous.session.accountId,
            actor = null,
            circleId = null,
            kind = EventKind.SessionEnded(reason)
        )
        evaluate(event)
    }

    /** The whole pipeline for one event. Public so tests can submit deterministic events. */
    suspend fun evaluate(event: CiravaEvent) = mutex.withLock {
        drainDeferredIfQuietOver()
        evaluateLocked(event)
    }

    /** Re-evaluates what was held during a quiet period. Called on foreground and before any new evaluation. */
    suspend fun flushDeferred() = mutex.withLock {
        val held = deferred.toList()
        deferred.clear()
        held.forEach { evaluateLocked(it) }
    }

    private suspend fun drainDeferredIfQuietOver() {
        if (deferred.isEmpty() || preferences.preferences.value.quiet.isActive(clock.instant(), zone.current())) return
        val held = deferred.toList()
        deferred.clear()
        held.forEach { evaluateLocked(it) }
    }

    private suspend fun evaluateLocked(event: CiravaEvent) {
        val now = clock.instant()
        val alert = event.alertId
        // Heard as an emergency contact after the circle told them: the circle's version is the better one -- it opens
        // the alert and lets them say they've seen it -- so this one adds nothing.
        if (alert != null && event.kind is EventKind.EmergencyContactAlert && alert in alertsTold) {
            record(event, NotificationDecision.Suppress(DecisionReason.Duplicate), now)
            return
        }
        val context = PolicyContext(
            preferences = preferences.preferences.value,
            now = now,
            zone = zone.current(),
            appInForeground = foreground.isForeground.value,
            ledger = ledger,
            budget = budget,
            mutedConversations = if (event.category == EventCategory.Messaging) messagingService.mutedConversations(event.recipient) else emptySet(),
            openConversation = messagingService.openConversation.value
        )
        val decision = NotificationPolicy.decide(event, context)
        when (decision) {
            is NotificationDecision.DeliverNow -> deliver(event, decision.groupKey, now)
            is NotificationDecision.Group -> fold(event, decision.groupKey, now)
            is NotificationDecision.Defer -> deferred.addLast(event)
            is NotificationDecision.InAppOnly -> showInApp(event)
            is NotificationDecision.Suppress -> Unit
        }
        if (alert != null && decision !is NotificationDecision.Suppress && decision !is NotificationDecision.Defer) {
            alertsTold[alert] = now
            while (alertsTold.size > MAX_ALERTS_TOLD) alertsTold.remove(alertsTold.keys.first())
            // The circle's version arrived after the contact's: it takes the contact line's place in the app, as it took its
            // place in the tray.
            if (event.kind !is EventKind.EmergencyContactAlert) {
                inAppMutable.update { list -> list.filterNot { it.actOnAlert == alert && it.target == NotificationTarget.OpenEmergencyContacts } }
            }
        }
        // Recorded after delivery, so an observer that sees the decision can also see its effect.
        record(event, decision, now)
    }

    /** The alert is over, as the server told somebody's emergency contact: no line still asks to act on it. */
    fun settle(alert: com.cirava.app.domain.safety.SafetyAlertId) = inAppMutable.update { list -> list.filterNot { it.actOnAlert == alert } }

    fun dismissInApp(id: String) = inAppMutable.update { list -> list.filterNot { it.id == id } }

    private suspend fun deliver(event: CiravaEvent, groupKey: String?, now: Instant) {
        val notification = NotificationTemplates.render(event, circleName(event), groupKey)
        val count = groupKey?.let { groupCount(it, now) } ?: 0
        delivery.ensureChannels()
        delivery.show(notification, count, groupKey?.let { summaryText(event, count) })
        ledger.record(event, groupKey, now)
    }

    private suspend fun fold(event: CiravaEvent, groupKey: String, now: Instant) {
        val count = groupCount(groupKey, now)
        val notification = NotificationTemplates.render(event, circleName(event), groupKey)
        delivery.showGroupSummaryOnly(groupKey, notification.channel, count, summaryText(event, count), notification.target)
        ledger.record(event, groupKey, now)
    }

    private suspend fun summaryText(event: CiravaEvent, count: Int): UiText =
        if (event.category == EventCategory.Messaging) NotificationTemplates.conversationSummary(count, circleName(event))
        else NotificationTemplates.groupSummary(count, circleName(event))

    /**
     * What the group summary counts: this delivery plus the ones the ledger holds for
     * the group inside the budget window — the same window that decided to fold. A
     * lifetime counter would keep growing long after the tray was cleared.
     */
    private fun groupCount(groupKey: String, now: Instant): Int =
        ledger.countInGroupSince(groupKey, now.minus(budget.window.toJavaDuration())) + 1

    private suspend fun showInApp(event: CiravaEvent) {
        val n = NotificationTemplates.render(event, circleName(event), null)
        val actOn = when (val k = event.kind) {
            is EventKind.CheckInMissed -> k.alertId
            is EventKind.HelpRequested -> k.alertId
            is EventKind.RouteDeviation -> k.alertId
            is EventKind.EmergencyContactAlert -> k.alertId
            else -> null
        }
        inAppMutable.update { it + InAppMessage(event.id.value, n.title, n.text, n.target, actOn, urgent = event.priority == EventPriority.Urgent) }
    }

    private suspend fun circleName(event: CiravaEvent): String? =
        event.circleId?.let { circles.getCircle(it)?.displayName }

    private suspend fun subject(): AccountId? =
        (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId

    private fun record(event: CiravaEvent, decision: NotificationDecision, at: Instant) {
        recentMutable.update { (listOf(DecisionRecord(event, decision, at)) + it).take(RECENT_LIMIT) }
    }

    private companion object {
        const val RECENT_LIMIT = 50
    }
}

private const val MAX_ALERTS_TOLD = 200
