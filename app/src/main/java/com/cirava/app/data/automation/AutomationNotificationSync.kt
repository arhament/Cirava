package com.cirava.app.data.automation

import com.cirava.app.domain.automation.AutomationGateway
import com.cirava.app.domain.automation.AutomationSync
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.contract.v1.PushKeys
import kotlinx.coroutines.flow.first
import java.time.Clock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Remind me", "notify" and "tell my circle" reaching a person (docs/adr/0046, 2026-11-24).
 *
 * The wake-up names the rule and nothing else. This asks the server for the rules this person may see —
 * their own, then their circles' — and shows a notification only if it is one of them; a rule that is
 * not theirs to know about stays unknown.
 */
class AutomationNotifier(
    private val me: () -> AccountId?,
    private val gateway: AutomationGateway,
    private val circles: suspend (AccountId) -> List<String>,
    private val clock: Clock,
    private val emit: suspend (CiravaEvent) -> Unit
) {
    suspend fun onWakeUp(wakeUp: PushWakeUp) {
        val me = me() ?: return
        val rule = find(wakeUp.targetId, me) ?: return
        emit(
            CiravaEvent(
                // The event's own id: the same firing delivered twice is one notification.
                id = EventId(wakeUp.eventId),
                occurredAt = clock.instant(),
                category = EventCategory.Planner,
                priority = EventPriority.Normal,
                recipient = me,
                actor = rule.owner.takeIf { it != me },
                circleId = rule.circleId,
                kind = EventKind.AutomationFired(rule.id.value)
            )
        )
    }

    private suspend fun find(id: String, me: AccountId) =
        (gateway.mine() as? AutomationSync.Ok)?.value?.firstOrNull { it.rule.id.value == id }?.rule
            ?: circles(me).firstNotNullOfOrNull { circle ->
                (gateway.inCircle(circle) as? AutomationSync.Ok)?.value?.firstOrNull { it.rule.id.value == id }?.rule
            }
}

/** Starts [AutomationNotifier] on push. */
@Singleton
class AutomationNotificationSync @Inject constructor(
    private val identity: IdentityRepository,
    gateway: Optional<AutomationGateway>,
    private val circles: CircleRepository,
    private val push: RemotePushDelivery,
    notifications: NotificationService,
    clock: Clock
) {
    private val notifier = gateway.orElse(null)?.let { g ->
        AutomationNotifier(
            me = { (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId },
            gateway = g,
            circles = { me -> circles.observeCirclesFor(me).first().map { it.id.value } },
            clock = clock,
            emit = { notifications.evaluate(it) }
        )
    }
    private var started = false

    fun start() {
        val notifier = notifier ?: return
        if (started) return
        started = true
        push.onWakeUp { if (it.targetType == PushKeys.TARGET_AUTOMATION) notifier.onWakeUp(it) }
    }
}
