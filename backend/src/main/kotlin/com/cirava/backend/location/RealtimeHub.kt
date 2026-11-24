package com.cirava.backend.location

import com.cirava.backend.persistence.RedisStore
import com.cirava.backend.sessions.Actor
import com.cirava.contract.v1.MemberLocationDto
import com.cirava.contract.v1.RealtimeLimits
import com.cirava.contract.v1.RealtimeServerFrame
import com.cirava.contract.v1.SharedTripDto
import io.opentelemetry.api.OpenTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The realtime side of the location cloud (docs/adr/0039). A connection belongs to an
 * authenticated session and device; it may subscribe to circles it is a member of;
 * and it receives a member's point only after the evaluator, over rows, said it may.
 * The hub never broadcasts and never trusts a client to filter: the recipients of a
 * publish are decided by the server ([LocationService.publish] returns them) and each
 * one's connections get exactly their frame.
 *
 * Instances share fan-out through one Redis channel so a viewer on instance A hears a
 * publish taken by instance B. Redis carries nothing durable: a message missed while
 * an instance was between subscriptions is recovered by the phone's next snapshot,
 * which is what the snapshot exists for.
 */
class RealtimeHub(
    private val redis: RedisStore?,
    private val instanceId: String = UUID.randomUUID().toString(),
    telemetry: OpenTelemetry = OpenTelemetry.noop()
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(RealtimeHub::class.java)
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }
    private val meter = telemetry.getMeter("cirava.realtime")
    private val delivered = meter.counterBuilder("cirava.realtime.delivered").build()
    private val dropped = meter.counterBuilder("cirava.realtime.dropped").build()

    /** One connection: its actor and the frames waiting to be written by its route handler. */
    class Connection(val id: String, val actor: Actor, val openedAt: Instant) {
        val outbound: Channel<RealtimeServerFrame> = Channel(capacity = 256)
        val subscriptions: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    }

    private val connections = ConcurrentHashMap<String, Connection>()
    /** Every connection of an account, so "wake every device of this person" is one lookup. */
    private val byAccount = ConcurrentHashMap<UUID, MutableSet<String>>()
    private var bridge: AutoCloseable? = null

    init {
        bridge = redis?.let { r ->
            runCatching { r.subscribe(CHANNEL) { message -> onBridged(message) } }
                .onFailure { log.warn("realtime.bridge.unavailable reason={}", it::class.simpleName) }.getOrNull()
        }
    }

    val connectionCount: Int get() = connections.size

    /** Registers a connection; a device may hold one, and the previous one is told it was replaced. */
    fun open(actor: Actor, now: Instant): Connection {
        val replaced = connections.values.filter { it.actor.sessionId == actor.sessionId }
        replaced.forEach { close(it, RealtimeServerFrame.Closing("Replaced")) }
        val c = Connection(UUID.randomUUID().toString(), actor, now)
        connections[c.id] = c
        byAccount.getOrPut(actor.accountId) { ConcurrentHashMap.newKeySet() }.add(c.id)
        return c
    }

    fun close(c: Connection, closing: RealtimeServerFrame.Closing? = null) {
        if (connections.remove(c.id) == null) return
        byAccount[c.actor.accountId]?.remove(c.id)
        closing?.let { c.outbound.trySend(it) }
        c.outbound.close()
    }

    /** The route handler decided (with the service) that this connection may follow the circle. */
    fun subscribe(c: Connection, circleId: UUID): Boolean {
        if (c.subscriptions.size >= RealtimeLimits.MAX_SUBSCRIPTIONS_PER_CONNECTION && circleId !in c.subscriptions) return false
        c.subscriptions += circleId
        return true
    }

    fun unsubscribe(c: Connection, circleId: UUID) { c.subscriptions -= circleId }

    /** Every connection of every listed account that follows [circleId] gets the frame. Local instance only. */
    private fun deliverLocal(recipients: Set<UUID>, circleId: UUID, frame: RealtimeServerFrame) {
        for (account in recipients) {
            val ids = byAccount[account] ?: continue
            for (id in ids) {
                val c = connections[id] ?: continue
                if (circleId !in c.subscriptions) continue
                if (c.outbound.trySend(frame).isSuccess) delivered.add(1) else dropped.add(1)
            }
        }
    }

    /**
     * A point was accepted. [recipients] are the accounts the service found entitled; the frame
     * carries the member's point and the circles it applies to are those where the recipient
     * subscribed *and* holds the grant — the hub delivers per (recipient, subscribed circle) and
     * the caller has already filtered recipients per circle.
     */
    fun publishLocation(recipientsByCircle: Map<UUID, Set<UUID>>, member: MemberLocationDto) {
        recipientsByCircle.forEach { (circleId, recipients) ->
            deliverLocal(recipients, circleId, RealtimeServerFrame.Location(circleId.toString(), member))
        }
        bridge("location", recipientsByCircle, bodyJson = json.encodeToString(MemberLocationDto.serializer(), member), subject = member.accountId, state = null)
    }

    /** A grant began or ended: the recipient's devices are told, so a marker appears after a fetch or disappears now. */
    fun publishVisibility(circleId: UUID, subject: UUID, recipient: UUID, state: String) {
        val frame = RealtimeServerFrame.Visibility(circleId.toString(), subject.toString(), state)
        deliverLocal(setOf(recipient), circleId, frame)
        bridge("visibility", mapOf(circleId to setOf(recipient)), bodyJson = null, subject = subject.toString(), state = state)
    }

    /**
     * A shared trip started or moved on. The frame carries the whole shared view, so a viewer
     * updates without a fetch; the caller has already decided, per circle, who may see it
     * (docs/adr/0043). Nothing geometric is in the frame because nothing geometric is stored.
     */
    fun publishTrip(recipientsByCircle: Map<UUID, Set<UUID>>, trip: SharedTripDto) {
        recipientsByCircle.forEach { (circleId, recipients) ->
            deliverLocal(recipients, circleId, RealtimeServerFrame.Trip(circleId.toString(), trip))
        }
        bridge("trip", recipientsByCircle, bodyJson = json.encodeToString(SharedTripDto.serializer(), trip), subject = trip.accountId, state = null)
    }

    /**
     * A trip stopped being visible here: arrival, the traveller stopping, a revocation or an
     * expiry. Sent so the viewer drops it at once rather than at the next fetch — a share that
     * has been withdrawn must stop showing immediately, not eventually.
     */
    fun publishTripEnded(recipientsByCircle: Map<UUID, Set<UUID>>, tripId: UUID, reason: String) {
        recipientsByCircle.forEach { (circleId, recipients) ->
            deliverLocal(recipients, circleId, RealtimeServerFrame.TripEnded(circleId.toString(), tripId.toString(), reason))
        }
        bridge("tripEnded", recipientsByCircle, bodyJson = null, subject = tripId.toString(), state = reason)
    }

    /**
     * Something in a circle's planner changed (docs/adr/0044). Deliberately only a kind and an id:
     * the recipient fetches the object through the authorized read, so a frame can never disclose
     * what a permission would have refused — and an invite-only gathering reaches only the people
     * the caller listed.
     */
    fun publishPlanner(circleId: UUID, recipients: Set<UUID>, kind: String, id: String) {
        if (recipients.isEmpty()) return
        deliverLocal(recipients, circleId, RealtimeServerFrame.Planner(circleId.toString(), kind, id))
        bridge("planner", mapOf(circleId to recipients), bodyJson = null, subject = id, state = kind)
    }

    /**
     * Something in a conversation changed (docs/adr/0045).
     *
     * **Delivered by account, not by subscription**, which is the one place messaging could not reuse
     * the existing path. Every other frame is addressed to a circle a connection has asked to follow;
     * a direct conversation has no circle to ask about, so there is nothing to subscribe to. The hub
     * already keeps a connection index per account for exactly this kind of lookup, so the recipients
     * the caller worked out from conversation membership are woken directly.
     *
     * That is safe because the frame carries only a kind, a sequence and an id: the phone then reads
     * the conversation through the authorized endpoint, which is where membership is checked again.
     * A frame is a nudge, never a disclosure — so not having a subscription to filter on costs
     * nothing, and removes a whole class of "did this device remember to subscribe" bugs.
     */
    fun publishMessaging(conversationId: UUID, recipients: Set<UUID>, kind: String, sequence: Long, id: String) {
        if (recipients.isEmpty()) return
        deliverToAccounts(recipients, RealtimeServerFrame.Messaging(conversationId.toString(), kind, sequence, id))
        bridge("messaging", mapOf(conversationId to recipients), bodyJson = null, subject = "$sequence:$id", state = kind)
    }

    /**
     * Something happened to a call (docs/adr/0050): to the other participant's every connection, by
     * account. Carries the call id and the event only; the phone reads the call through the authorized route.
     */
    fun publishCall(recipients: Set<UUID>, callId: UUID, event: String) {
        if (recipients.isEmpty()) return
        deliverToAccounts(recipients, RealtimeServerFrame.Call(callId.toString(), event))
        bridge("call", mapOf(callId to recipients), bodyJson = null, subject = callId.toString(), state = event)
    }

    /**
     * What a push would have said, to the same people's open connections (see [RealtimeServerFrame.WakeUp]).
     * By account: an emergency contact or a person just removed follows no circle the event is about.
     */
    fun publishWakeUp(recipients: Set<UUID>, eventId: String, targetType: String, targetId: String) {
        if (recipients.isEmpty() || targetType !in com.cirava.contract.v1.PushKeys.LIVE_TARGETS) return
        val event = runCatching { UUID.fromString(eventId) }.getOrNull() ?: return
        deliverToAccounts(recipients, RealtimeServerFrame.WakeUp(eventId, targetType, targetId))
        bridge("wakeUp", mapOf(event to recipients), bodyJson = null, subject = targetId, state = targetType)
    }

    /**
     * Every connection of every listed account, with no subscription to satisfy. Local instance only.
     *
     * Used where the *server* decided the recipients from durable membership rather than from what a
     * client asked to follow — see [publishMessaging] for why that is the right shape for a
     * conversation and the wrong one for a circle.
     */
    private fun deliverToAccounts(recipients: Set<UUID>, frame: RealtimeServerFrame) {
        for (account in recipients) {
            val ids = byAccount[account] ?: continue
            for (id in ids) {
                val c = connections[id] ?: continue
                if (c.outbound.trySend(frame).isSuccess) delivered.add(1) else dropped.add(1)
            }
        }
    }

    /** Membership ended or a session was revoked: drop subscriptions and connections at once. */
    fun dropSubscriptions(account: UUID, circleId: UUID) {
        byAccount[account]?.mapNotNull { connections[it] }?.forEach { it.subscriptions -= circleId }
        bridge("drop", mapOf(circleId to setOf(account)), bodyJson = null, subject = account.toString(), state = null)
    }

    fun closeSession(sessionId: UUID) {
        connections.values.filter { it.actor.sessionId == sessionId }.forEach { close(it, RealtimeServerFrame.Closing("SessionEnded")) }
    }

    private fun bridge(kind: String, recipientsByCircle: Map<UUID, Set<UUID>>, bodyJson: String?, subject: String, state: String?) {
        val r = redis ?: return
        val payload = buildJsonObject {
            put("from", instanceId); put("kind", kind); put("subject", subject)
            state?.let { put("state", it) }
            bodyJson?.let { put("body", it) }
            put("targets", recipientsByCircle.entries.joinToString(";") { (c, rs) -> c.toString() + ":" + rs.joinToString(",") })
        }.toString()
        // Fire and forget; a failure here costs at most one frame on another instance, which the next snapshot repairs.
        val scope = bridgeScope ?: return
        scope.launch { runCatching { r.publish(CHANNEL, payload) }.onFailure { log.debug("realtime.bridge.publish_failed reason={}", it::class.simpleName) } }
    }

    /** Set by the application so bridge publishes have a scope; tests may leave it null. */
    @Volatile var bridgeScope: CoroutineScope? = null

    private fun onBridged(message: String) {
        val o = runCatching { json.parseToJsonElement(message).jsonObject }.getOrNull() ?: return
        if (o["from"]?.jsonPrimitive?.content == instanceId) return
        val targets = o["targets"]?.jsonPrimitive?.content ?: return
        val recipientsByCircle = targets.split(';').filter { it.isNotBlank() }.associate { entry ->
            val (c, rs) = entry.split(':', limit = 2)
            UUID.fromString(c) to rs.split(',').filter { it.isNotBlank() }.map { UUID.fromString(it) }.toSet()
        }
        when (o["kind"]?.jsonPrimitive?.content) {
            "location" -> {
                val member = o["body"]?.jsonPrimitive?.content?.let { runCatching { json.decodeFromString(MemberLocationDto.serializer(), it) }.getOrNull() } ?: return
                recipientsByCircle.forEach { (circleId, rs) -> deliverLocal(rs, circleId, RealtimeServerFrame.Location(circleId.toString(), member)) }
            }
            "visibility" -> {
                val subject = o["subject"]?.jsonPrimitive?.content ?: return
                val state = o["state"]?.jsonPrimitive?.content ?: return
                recipientsByCircle.forEach { (circleId, rs) -> deliverLocal(rs, circleId, RealtimeServerFrame.Visibility(circleId.toString(), subject, state)) }
            }
            "trip" -> {
                val trip = o["body"]?.jsonPrimitive?.content?.let { runCatching { json.decodeFromString(SharedTripDto.serializer(), it) }.getOrNull() } ?: return
                recipientsByCircle.forEach { (circleId, rs) -> deliverLocal(rs, circleId, RealtimeServerFrame.Trip(circleId.toString(), trip)) }
            }
            "tripEnded" -> {
                val tripId = o["subject"]?.jsonPrimitive?.content ?: return
                val reason = o["state"]?.jsonPrimitive?.content ?: return
                recipientsByCircle.forEach { (circleId, rs) -> deliverLocal(rs, circleId, RealtimeServerFrame.TripEnded(circleId.toString(), tripId, reason)) }
            }
            "planner" -> {
                val id = o["subject"]?.jsonPrimitive?.content ?: return
                val kind = o["state"]?.jsonPrimitive?.content ?: return
                recipientsByCircle.forEach { (circleId, rs) ->
                    deliverLocal(rs, circleId, RealtimeServerFrame.Planner(circleId.toString(), kind, id))
                }
            }
            "messaging" -> {
                // The key in `targets` is a conversation here rather than a circle, and delivery is
                // by account, matching `publishMessaging` on the instance that sent it.
                val subject = o["subject"]?.jsonPrimitive?.content ?: return
                val kind = o["state"]?.jsonPrimitive?.content ?: return
                val sequence = subject.substringBefore(':').toLongOrNull() ?: return
                val id = subject.substringAfter(':')
                recipientsByCircle.forEach { (conversationId, rs) ->
                    deliverToAccounts(rs, RealtimeServerFrame.Messaging(conversationId.toString(), kind, sequence, id))
                }
            }
            "call" -> {
                val event = o["state"]?.jsonPrimitive?.content ?: return
                recipientsByCircle.forEach { (callId, rs) -> deliverToAccounts(rs, RealtimeServerFrame.Call(callId.toString(), event)) }
            }
            "wakeUp" -> {
                val target = o["subject"]?.jsonPrimitive?.content ?: return
                val type = o["state"]?.jsonPrimitive?.content ?: return
                recipientsByCircle.forEach { (eventId, rs) -> deliverToAccounts(rs, RealtimeServerFrame.WakeUp(eventId.toString(), type, target)) }
            }
            "drop" -> recipientsByCircle.forEach { (circleId, rs) -> rs.forEach { a -> byAccount[a]?.mapNotNull { connections[it] }?.forEach { it.subscriptions -= circleId } } }
        }
    }

    override fun close() {
        connections.values.toList().forEach { close(it, RealtimeServerFrame.Closing("ServerStopping")) }
        runCatching { bridge?.close() }
    }

    companion object {
        const val CHANNEL = "cirava:realtime"
    }
}
