package com.cirava.backend.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.messaging.MessagingService
import com.cirava.backend.persistence.Db
import com.cirava.backend.planner.PlannerService
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

/**
 * What a rule actually does, routed through the service that already owns the thing being done
 * (docs/adr/0046).
 *
 * ## Why nothing here is new machinery
 *
 * A task goes through `PlannerService.createTask`, an announcement through `postAnnouncement`, a
 * message through `MessagingService.send` — each called **as the rule's owner**, each authorizing
 * internally. That is the second of two independent refusals: `AutomationService` asks the evaluator
 * before recording, and these services ask it again before acting. A dispatch that wrote rows itself
 * would have exactly one gate, and it would be the one I wrote.
 *
 * Notifications go through the transactional outbox, which is what already reaches a phone (ADR 0035,
 * 0036). There is no automation notification manager and no automation socket: the brief forbids them
 * and the existing path is better tested than a new one would be.
 */
class BackendAutomationActions(
    private val db: Db,
    private val planner: PlannerService,
    private val messaging: MessagingService,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    /** Check-ins (docs/adr/0048). Optional only so tests that predate it construct as before. */
    private val safety: com.cirava.backend.safety.SafetyService? = null,
    /** Terms of use (2026-11-29): a task, announcement or message waits for the owner's acceptance like their own would. */
    private val allowsContent: suspend (UUID) -> Boolean = { true }
) : AutomationActions {

    private val log = LoggerFactory.getLogger(BackendAutomationActions::class.java)

    override suspend fun perform(rule: Automation, fact: ActivityFact) {
        val owner = UUID.fromString(rule.owner.value)
        val now = clock.instant()
        when (val action = rule.action) {
            // The three that reach a person go through the notification pipeline. The payload names
            // the rule and carries no trigger detail: a lock screen must not say where somebody went
            // (docs/adr/0046, and the same rule ADR 0045 held for message bodies).
            is AutomationAction.Notify -> notify(rule, listOf(action.recipient), now)
            AutomationAction.NotifyCircle -> notifyCircle(rule, now)
            AutomationAction.RemindMe -> notify(rule, listOf(rule.owner), now)

            is AutomationAction.CreateTask -> {
                val circle = rule.circleId ?: return
                if (!allowsContent(owner)) { recordRefusal(rule, TERMS_NOT_ACCEPTED); return }
                val outcome = planner.createTask(
                    actor = owner,
                    circleId = UUID.fromString(circle.value),
                    draft = Task(
                        id = TaskId(UUID.randomUUID().toString()),
                        circleId = circle,
                        creator = rule.owner,
                        title = action.title,
                        dueAt = null,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                recordRefusal(rule, outcome.refusalOrNull())
            }

            is AutomationAction.Announce -> {
                val circle = rule.circleId ?: return
                if (!allowsContent(owner)) { recordRefusal(rule, TERMS_NOT_ACCEPTED); return }
                val outcome = planner.postAnnouncement(
                    actor = owner,
                    circleId = UUID.fromString(circle.value),
                    draft = Announcement(
                        id = AnnouncementId(UUID.randomUUID().toString()),
                        circleId = circle,
                        author = rule.owner,
                        body = action.text,
                        postedAt = now,
                        expiresAt = now.plusSeconds(ANNOUNCEMENT_LIFETIME_SECONDS)
                    )
                )
                recordRefusal(rule, outcome.refusalOrNull())
            }

            is AutomationAction.StartCheckIn -> {
                val circle = rule.circleId ?: return
                val safety = safety ?: run { log.info("automation.checkin_unavailable rule={}", rule.id.value); return }
                // One running check-in per person: a rule never stacks a second deadline on one the
                // person is already keeping (docs/adr/0048).
                if (safety.hasActiveSession(owner)) {
                    recordRefusal(rule, "CheckInAlreadyRunning")
                    return
                }
                val session = com.cirava.app.domain.safety.SafetySession(
                    // From the execution's identity, so a retry is the same check-in, as for messages.
                    id = com.cirava.app.domain.safety.SafetySessionId(UUID.nameUUIDFromBytes("checkin:${rule.id.value}:${rule.version}:${fact.factId}".toByteArray()).toString()),
                    subject = rule.owner,
                    audience = circle,
                    kind = com.cirava.app.domain.safety.SafetySessionKind.CheckIn,
                    note = null,
                    createdAt = now,
                    expectedUntil = now.plus(action.duration),
                    watching = action.arriveAtPlaceId?.let { com.cirava.app.domain.safety.SafetyWatch.ArrivingAtPlace(it) }
                )
                // Authorized again inside: StartSafetySession for the owner on this circle, now.
                val outcome = safety.startSession(owner, session)
                recordRefusal(rule, (outcome as? com.cirava.backend.safety.SafetyOutcome.Err)?.failure?.let { it::class.simpleName })
            }

            is AutomationAction.SendMessage -> {
                val circle = rule.circleId ?: return
                if (!allowsContent(owner)) { recordRefusal(rule, TERMS_NOT_ACCEPTED); return }
                // The circle's own conversation, opened if this is the first thing ever sent to it —
                // `conversationForCircle` is idempotent, so an automation cannot create a second one.
                val opened = messaging.openCircleConversation(owner, UUID.fromString(circle.value))
                val conversation = (opened as? com.cirava.backend.messaging.MessagingOutcome.Ok)?.value?.conversation?.id?.value?.let { java.util.UUID.fromString(it) }
                if (conversation == null) {
                    log.info("automation.message_no_conversation rule={}", rule.id.value)
                    return
                }
                val outcome = messaging.send(
                    actor = owner,
                    conversationId = conversation,
                    // Derived from the execution's identity rather than random, so a retry at this
                    // layer is the same message: the messaging idempotency constraint then does the
                    // rest, which is why this is a UUID *of* the key and not a fresh one.
                    clientMessageId = UUID.nameUUIDFromBytes("${rule.id.value}:${rule.version}:${fact.factId}".toByteArray()),
                    operationId = UUID.nameUUIDFromBytes("op:${rule.id.value}:${rule.version}:${fact.factId}".toByteArray()),
                    rawBody = action.body,
                    clientCreatedAt = now
                )
                recordRefusal(rule, outcome.refusalOrNull())
            }
        }
    }

    /**
     * An in-app and push notification, through the outbox.
     *
     * The payload is the rule's id and the recipients, and nothing else. Not the trigger, not the
     * place, not the author's words: a notification payload is readable on a lock screen and is
     * stored by the platform, and "Mum arrived at the hospital" is not a thing to leak there.
     */
    private suspend fun notify(rule: Automation, recipients: List<AccountId>, now: java.time.Instant) {
        if (recipients.isEmpty()) return
        db.transaction { tx ->
            outbox.append(
                tx,
                aggregateType = "Automation",
                aggregateId = rule.id.value,
                eventType = "AutomationFired",
                payloadJson = """{"automationId":"${rule.id.value}","version":${rule.version},"recipients":[${recipients.joinToString(",") { "\"${it.value}\"" }}]}"""
            )
        }
    }

    private suspend fun notifyCircle(rule: Automation, now: java.time.Instant) {
        val circle = rule.circleId ?: return
        db.transaction { tx ->
            outbox.append(
                tx,
                aggregateType = "Automation",
                aggregateId = rule.id.value,
                eventType = "AutomationFired",
                payloadJson = """{"automationId":"${rule.id.value}","version":${rule.version},"circleId":"${circle.value}"}"""
            )
        }
    }

    /**
     * A refusal from the service that owns the action is logged by reason code and nothing else.
     *
     * It reaches the execution record through the pre-check in `AutomationService`, which is the one
     * that runs inside the transaction. This is the belt to that braces: if the two ever disagree,
     * the service's own answer wins and this line is how anybody finds out.
     */
    private fun recordRefusal(rule: Automation, reason: String?) {
        if (reason != null) log.info("automation.action_refused rule={} reason={}", rule.id.value, reason)
    }

    private fun <T> com.cirava.backend.planner.PlannerOutcome<T>.refusalOrNull(): String? = when (this) {
        is com.cirava.backend.planner.PlannerOutcome.Ok -> null
        is com.cirava.backend.planner.PlannerOutcome.Err -> failure::class.simpleName
    }

    private fun <T> com.cirava.backend.messaging.MessagingOutcome<T>.refusalOrNull(): String? = when (this) {
        is com.cirava.backend.messaging.MessagingOutcome.Ok -> null
        is com.cirava.backend.messaging.MessagingOutcome.Err -> failure::class.simpleName
    }

    private companion object {
        /** A week, matching what the planner's own announcement UI offers as its default. */
        const val ANNOUNCEMENT_LIFETIME_SECONDS = 7L * 24 * 3600
        const val TERMS_NOT_ACCEPTED = com.cirava.contract.v1.TermsReasons.TERMS_NOT_ACCEPTED
    }
}
