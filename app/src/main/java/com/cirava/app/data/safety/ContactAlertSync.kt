package com.cirava.app.data.safety

import android.content.Context
import androidx.core.content.edit
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.safety.ContactAlert
import com.cirava.app.domain.safety.ContactsResult
import com.cirava.app.domain.safety.EmergencyContactsGateway
import com.cirava.app.domain.safety.SafetyRepository
import com.cirava.contract.v1.PushKeys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tells this person when somebody who listed them as an emergency contact needs them (recovery audit
 * R9). The server wakes the phone with [PushKeys.TARGET_CONTACT_ALERT]; this reads
 * `/v1/safety/contact-alerts` and announces each **open** alert once, as an urgent safety
 * notification through the same policy as a circle alert. Also read on every foreground, so a phone
 * that was off when the wake-up came still hears it when opened.
 */
@Singleton
class ContactAlertSync @Inject constructor(
    private val identity: IdentityRepository,
    gateway: Optional<EmergencyContactsGateway>,
    private val push: RemotePushDelivery,
    private val foreground: AppForegroundState,
    private val notifications: NotificationService,
    private val announced: AnnouncedContactAlerts,
    private val safety: SafetyRepository,
    private val scope: CoroutineScope
) {
    private val gateway: EmergencyContactsGateway? = gateway.orElse(null)
    private val one = Mutex()
    private var started = false

    fun start() {
        if (started || gateway == null) return
        started = true
        scope.launch {
            identity.awaitSessionState()
            combine(identity.sessionState, foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (state, inForeground) ->
                if (state is SessionState.Authenticated && inForeground) { check(); checkRequests() }
                // Whoever signs in next on this phone starts with nothing from the person before.
                if (state is SessionState.Unauthenticated || state is SessionState.Revoked) announced.clear()
            }
        }
        push.onWakeUp {
            if (it.targetType == PushKeys.TARGET_CONTACT_ALERT) check()
            if (it.targetType == PushKeys.TARGET_CONTACT_REQUEST) checkRequests()
        }
    }

    /** One read; returns the alerts it announced. Unreachable announces nothing and remembers nothing. */
    suspend fun check(): List<ContactAlert> = one.withLock {
        val gateway = gateway ?: return@withLock emptyList()
        val me = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@withLock emptyList()
        val alerts = (gateway.incomingAlerts() as? ContactsResult.Ok)?.value ?: return@withLock emptyList()
        val fresh = alerts.filter { !it.resolved && it.subject != me && !announced.contains(it.alertId.value) }
        fresh.forEach { alert ->
            notifications.evaluate(eventFor(alert, me))
            announced.add(alert.alertId.value)
        }
        over(alerts, announced).forEach { alert ->
            notifications.settle(alert.alertId)
            // Somebody who is also in the circle hears it from the circle; once is enough for good news.
            if (safety.getAlert(alert.alertId) == null) notifications.evaluate(resolvedEventFor(alert, me))
            announced.add(resolvedKey(alert))
        }
        fresh
    }

    /**
     * Requests to be somebody's emergency contact that this phone has not announced (2026-11-24). Until
     * this, the wake-up for one only refreshed a screen that happened to be open: the person asked was
     * never told, and the person asking was left waiting on them.
     */
    suspend fun checkRequests(): List<com.cirava.app.domain.safety.IncomingContactRequest> = one.withLock {
        val gateway = gateway ?: return@withLock emptyList()
        val me = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@withLock emptyList()
        val requests = (gateway.incomingRequests() as? ContactsResult.Ok)?.value ?: return@withLock emptyList()
        val fresh = requests.filter { it.owner != me && !announced.contains(requestKey(it)) }
        fresh.forEach { request ->
            notifications.evaluate(requestEventFor(request, me))
            announced.add(requestKey(request))
        }
        fresh
    }

    companion object {
        /** Alerts this phone announced, now resolved, whose end it has not told yet. */
        fun over(alerts: List<ContactAlert>, announced: AnnouncedContactAlerts): List<ContactAlert> =
            alerts.filter { it.resolved && announced.contains(it.alertId.value) && !announced.contains(resolvedKey(it)) }

        fun resolvedKey(alert: ContactAlert) = "resolved:" + alert.alertId.value

        fun resolvedEventFor(alert: ContactAlert, me: AccountId) = CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = alert.createdAt,
            category = EventCategory.Safety,
            priority = EventPriority.Important,
            recipient = me,
            actor = alert.subject,
            circleId = null,
            kind = EventKind.EmergencyContactAlertResolved(alert.alertId)
        )

        /** Asked again later is a new question. */
        fun requestKey(r: com.cirava.app.domain.safety.IncomingContactRequest) = listOf("request", r.contactId.value, r.askedAt.epochSecond).joinToString(":")

        fun requestEventFor(request: com.cirava.app.domain.safety.IncomingContactRequest, me: AccountId) = CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = request.askedAt,
            category = EventCategory.Safety,
            priority = EventPriority.Normal,
            recipient = me,
            actor = request.owner,
            circleId = null,
            kind = EventKind.EmergencyContactRequested(request.contactId)
        )

        fun eventFor(alert: ContactAlert, me: AccountId) = CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = alert.createdAt,
            category = EventCategory.Safety,
            priority = EventPriority.Urgent,
            recipient = me,
            actor = alert.subject,
            circleId = null,
            kind = EventKind.EmergencyContactAlert(alert.alertId, alert.reason)
        )
    }
}

/** Which contact alerts this phone has already announced: alert ids only, nothing about anybody. */
interface AnnouncedContactAlerts {
    fun contains(alertId: String): Boolean
    fun add(alertId: String)
    fun clear()
}

class SharedPreferencesAnnouncedContactAlerts @Inject constructor(
    @ApplicationContext context: Context
) : AnnouncedContactAlerts {
    private val prefs = context.getSharedPreferences("cirava.contact_alerts", Context.MODE_PRIVATE)

    override fun contains(alertId: String): Boolean = alertId in ids()

    override fun add(alertId: String) {
        // Bounded: the server only ever returns the most recent fifty.
        val next = (ids() + alertId).toList().takeLast(MAX)
        prefs.edit { putString(KEY, next.joinToString(",")) }
    }

    override fun clear() = prefs.edit { clear() }

    private fun ids(): LinkedHashSet<String> =
        prefs.getString(KEY, null)?.split(',')?.filter { it.isNotBlank() }?.toCollection(LinkedHashSet()) ?: LinkedHashSet()

    private companion object {
        const val KEY = "announced"
        const val MAX = 200
    }
}
