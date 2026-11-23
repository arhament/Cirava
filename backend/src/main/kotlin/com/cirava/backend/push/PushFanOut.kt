package com.cirava.backend.push

import com.cirava.backend.events.OutboxEvent
import com.cirava.backend.events.OutboxSink
import com.cirava.backend.messaging.ConversationStore
import com.cirava.backend.persistence.Db
import com.cirava.contract.v1.PushKeys
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.metrics.LongCounter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

/**
 * The outbox sink of Phase 11e (docs/adr/0036): an event about a circle wakes every
 * phone of every person the circle concerns. The wake-up says which event and which
 * circle and nothing else; each phone then fetches what it may see over an
 * authenticated call. Idempotent by event id in the only sense that matters: a repeat
 * wakes the same phones to fetch the same fact.
 *
 * A dead token (the platform says the address is gone) is deleted here. A platform
 * that cannot take a wake-up now makes the whole event fail so the outbox retries it
 * with backoff and dead-letters it after the configured attempts — nothing is dropped
 * silently. With no sender bound (a staging environment before its push platform
 * exists) wake-ups are counted as dropped and the boot log says so.
 */
class PushFanOut(
    private val db: Db,
    private val tokens: PushTokenStore,
    private val sender: PushSender?,
    private val clock: Clock,
    telemetry: OpenTelemetry = OpenTelemetry.noop()
) : OutboxSink {
    private val log = LoggerFactory.getLogger(PushFanOut::class.java)
    private val json = Json { ignoreUnknownKeys = true }
    private val meter = telemetry.getMeter("cirava.push")
    private val sent: LongCounter = meter.counterBuilder("cirava.push.sent").build()
    private val dead: LongCounter = meter.counterBuilder("cirava.push.dead_tokens").build()
    private val unavailable: LongCounter = meter.counterBuilder("cirava.push.unavailable").build()
    private val dropped: LongCounter = meter.counterBuilder("cirava.push.dropped").build()

    /** Who an event wakes, and what it is about. Public so the recipient rule is testable without a sender. */
    data class Plan(val wakeUp: PushWakeUp, val accountIds: Set<UUID>)

    suspend fun plan(event: OutboxEvent): Plan? {
        val payload = runCatching { json.parseToJsonElement(event.payload).jsonObject }.getOrNull() ?: return null
        fun id(key: String): UUID? = payload[key]?.jsonPrimitive?.content?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        // A conversation is not a circle, and cannot be turned into one: a direct conversation has no
        // circle at all, so its recipients come from conversation membership rather than from a
        // circle's (docs/adr/0045). The sender is excluded — a phone does not need waking about what
        // it just sent.
        if (event.aggregateType == "Conversation") {
            val conversationId = runCatching { UUID.fromString(event.aggregateId) }.getOrNull() ?: return null
            val sender = id("senderId")
            val accounts = db.read { tx -> ConversationStore.activeMemberIds(tx, conversationId) } - setOfNotNull(sender)
            if (accounts.isEmpty()) return null
            return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_CONVERSATION, conversationId.toString()), accounts)
        }
        // Safety (Phase 18 recovery audit, R6). Every safety event was appended to the outbox and
        // reached nobody's phone: this planner only knew conversations, circles and invitations, so a
        // request for help or a missed check-in was recorded, marked `Sent`, and woke no device. The
        // audience is the circle's *active* members, as `SafetyService.audience` defines it — plus the
        // subject, whose own phone must learn what the server decided (an arrival that completed her
        // check-in, a miss the sweep observed, somebody acknowledging her alert).
        if (event.aggregateType == "SafetyAlert" || event.aggregateType == "SafetySession") {
            val circleId = id("circleId") ?: return null
            val accounts = db.read { tx ->
                tx.query("SELECT account_id FROM memberships WHERE circle_id = ? AND state = 'Active'", circleId) { rs -> rs.getObject("account_id", UUID::class.java) }
            }.toMutableSet().apply { addAll(listOfNotNull(id("subjectId"))) }
            if (accounts.isEmpty()) return null
            return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_SAFETY, circleId.toString()), accounts)
        }
        // A request to be somebody's emergency contact wakes exactly the person asked (R10).
        // An alert reaching a contact who uses Cirava wakes exactly that contact (R9). The circle's own
        // wake-up is the SafetyAlert branch above; a contact is usually not in the circle.
        if (event.aggregateType == "EmergencyContactAlert") {
            val contact = id("accountId") ?: return null
            return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_CONTACT_ALERT, event.aggregateId), setOf(contact))
        }
        // A call wakes exactly its other participant (docs/adr/0050): to ring, or to stop ringing.
        if (event.aggregateType == com.cirava.backend.calls.CallService.AGGREGATE) {
            val recipient = id("recipient") ?: return null
            return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_CALL, event.aggregateId), setOf(recipient))
        }
        // The planner (docs/adr/0044). Until this branch a new gathering, an edit, a cancellation, an
        // announcement and the reminder before a gathering woke nobody: they were realtime frames only,
        // so the people who most needed telling — the ones with the app closed — never heard. The
        // service decided who each change concerns (visibility and invitations are planner rules);
        // this only drops anybody who stopped being an active member before the event was delivered.
        if (event.aggregateType == com.cirava.backend.planner.PlannerPushEvents.AGGREGATE) {
            val target = com.cirava.backend.planner.PlannerPushEvents.targetFor(event.eventType) ?: return null
            val circleId = id("circleId") ?: return null
            val subject = payload["subject"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null
            val named = (payload["recipients"] as? kotlinx.serialization.json.JsonArray).orEmpty()
                .mapNotNull { runCatching { UUID.fromString(it.jsonPrimitive.content) }.getOrNull() }
                .toSet()
            if (named.isEmpty()) return null
            val active = db.read { tx ->
                tx.query("SELECT account_id FROM memberships WHERE circle_id = ? AND state = 'Active'", circleId) { rs -> rs.getObject("account_id", UUID::class.java) }
            }.toSet()
            val accounts = named intersect active
            if (accounts.isEmpty()) return null
            return Plan(PushWakeUp(event.id.toString(), target, subject), accounts)
        }
        if (event.aggregateType == "EmergencyContact") {
            val asked = id("accountId") ?: return null
            return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_CONTACT_REQUEST, event.aggregateId), setOf(asked))
        }
        val circleId = when (event.aggregateType) {
            "Circle" -> runCatching { UUID.fromString(event.aggregateId) }.getOrNull()
            "Invitation" -> id("circleId")
            else -> null
        } ?: return null
        // Everyone with a live standing in the circle, plus whoever the event names — the person who just
        // left or was removed has no live standing any more and must still learn it.
        val named = listOfNotNull(id("member"), id("recipient"), id("from"), id("to"))
        val accounts = db.read { tx ->
            tx.query("SELECT account_id FROM memberships WHERE circle_id = ? AND state IN ('Invited', 'Pending', 'Active', 'Suspended')", circleId) { rs -> rs.getObject("account_id", UUID::class.java) }
        }.toMutableSet().apply { addAll(named) }
        return Plan(PushWakeUp(event.id.toString(), PushKeys.TARGET_CIRCLE, circleId.toString()), accounts)
    }

    override suspend fun dispatch(event: OutboxEvent) {
        val plan = plan(event) ?: return
        val targets = db.read { tx -> tokens.tokensFor(tx, plan.accountIds, clock.instant()) }
        if (targets.isEmpty()) return
        val sender = sender
        if (sender == null) { dropped.add(targets.size.toLong()); return }
        var failed: String? = null
        val deadTokens = ArrayList<String>()
        for (t in targets) {
            when (val r = sender.send(t.token, plan.wakeUp)) {
                PushSendResult.Sent -> sent.add(1)
                is PushSendResult.DeadToken -> { dead.add(1); deadTokens += t.token }
                is PushSendResult.Unavailable -> { unavailable.add(1); failed = r.reason }
            }
        }
        if (deadTokens.isNotEmpty()) db.transaction { tx -> deadTokens.forEach { tokens.deleteToken(tx, it) } }
        log.info("push.fanout event={} type={} recipients={} tokens={} dead={} failed={}", event.id, event.eventType, plan.accountIds.size, targets.size, deadTokens.size, failed != null)
        if (failed != null) throw PushUnavailableException(failed)
    }
}

/** Raised so the outbox retries the event; carries the platform's reason, never a token. */
class PushUnavailableException(reason: String) : RuntimeException(reason)
