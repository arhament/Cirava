package com.cirava.backend.calls

import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.messaging.MessagingFailure
import com.cirava.backend.messaging.MessagingOutcome
import com.cirava.backend.messaging.MessagingService
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.CallEndReasons
import com.cirava.contract.v1.CallEvents
import com.cirava.contract.v1.CallLimits
import com.cirava.contract.v1.CallMedia
import com.cirava.contract.v1.CallStates
import com.cirava.contract.v1.IceServerDto
import com.cirava.contract.v1.StartCallRequest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class CallRow(
    val id: UUID,
    val conversationId: UUID,
    val caller: UUID,
    val callee: UUID,
    val media: String,
    val state: String,
    val offerSdp: String?,
    val answerSdp: String?,
    val createdAt: Instant,
    val answeredAt: Instant?,
    val endedAt: Instant?,
    val endedBy: UUID?,
    val callerSeenAt: Instant?,
    val calleeSeenAt: Instant?
) {
    fun other(than: UUID): UUID = if (than == caller) callee else caller
    val live: Boolean get() = state in CallStates.LIVE

    /**
     * The call as [viewer] may see it: each description goes only to the participant it is for, and
     * only while it is still the thing that participant needs (docs/adr/0050 decision 3).
     */
    fun toDto(viewer: UUID) = CallDto(
        callId = id.toString(), conversationId = conversationId.toString(),
        callerId = caller.toString(), calleeId = callee.toString(), media = media, state = state,
        createdAt = createdAt, answeredAt = answeredAt, endedAt = endedAt, endedBy = endedBy?.toString(),
        offerSdp = offerSdp.takeIf { viewer == callee && state == CallStates.RINGING },
        answerSdp = answerSdp.takeIf { viewer == caller && state == CallStates.ACTIVE }
    )
}

sealed interface CallFailure {
    data class Invalid(val reason: String, val message: String) : CallFailure
    /** Absent, or not this person's call: the same answer on purpose. */
    data object NotFound : CallFailure
    data class Denied(val reason: String) : CallFailure
    data object Busy : CallFailure
    /** The call has moved on; [current] is what it is now. */
    data class NotLive(val current: CallRow) : CallFailure
}

sealed interface CallOutcome<out T> {
    data class Ok<T>(val value: T) : CallOutcome<T>
    data class Err(val failure: CallFailure) : CallOutcome<Nothing>
}

/** A change, and who must hear about it now (by realtime frame; push goes through the outbox). */
data class CallChange(val call: CallRow, val notify: Set<UUID>, val event: String?)

/**
 * Calls (docs/adr/0050). The server holds each call's state and, briefly, the two descriptions; it
 * never sees media. Every transition names its cause, and the two that nobody causes — a ring nobody
 * answered, a call both phones stopped confirming — are applied whenever the call is next touched
 * and by the upkeep pass, so no dead phone leaves a call "in progress".
 */
class CallService(
    private val db: Db,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    private val messaging: MessagingService,
    private val ice: Ice = Ice()
) {
    /** The network path configuration (decision 5). Empty by default: host candidates only. */
    data class Ice(val stunUrls: List<String> = emptyList(), val turnUrls: List<String> = emptyList(), val turnSecret: String? = null) {
        val relayAvailable: Boolean get() = turnUrls.isNotEmpty() && turnSecret != null
        override fun toString() = "Ice(stun=${stunUrls.size}, turn=${turnUrls.size}, secret=${if (turnSecret == null) "absent" else "<redacted>"})"
    }

    private val ring = Duration.ofSeconds(CallLimits.RING_SECONDS)
    private val lostAfter = Duration.ofSeconds(CallLimits.LOST_AFTER_SECONDS)

    fun iceServers(actor: UUID): List<IceServerDto> {
        val servers = ArrayList<IceServerDto>()
        if (ice.stunUrls.isNotEmpty()) servers += IceServerDto(ice.stunUrls)
        if (ice.relayAvailable) {
            // The coturn REST convention: a username that carries its own expiry, and an HMAC of it.
            val username = "${clock.instant().plus(Duration.ofHours(1)).epochSecond}:$actor"
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(ice.turnSecret!!.toByteArray(), "HmacSHA1")) }
            servers += IceServerDto(ice.turnUrls, username, Base64.getEncoder().encodeToString(mac.doFinal(username.toByteArray())))
        }
        return servers
    }

    val relayAvailable: Boolean get() = ice.relayAvailable

    suspend fun start(actor: UUID, r: StartCallRequest): CallOutcome<CallChange> {
        val id = uuid(r.callId) ?: return invalid("callId is not an id")
        val conversationId = uuid(r.conversationId) ?: return invalid("conversationId is not an id")
        if (r.media != CallMedia.AUDIO && r.media != CallMedia.VIDEO) return invalid("media must be Audio or Video")
        validSdp(r.offerSdp)?.let { return it }
        return db.transaction { tx ->
            val now = clock.instant()
            find(tx, id)?.let { existing ->
                // A retried start is the same call; anything else reusing the id is a mistake.
                return@transaction if (existing.caller == actor && existing.conversationId == conversationId) CallOutcome.Ok(CallChange(settle(tx, existing, now), emptySet(), null))
                else invalid("That call id is already in use")
            }
            val partner = when (val p = messaging.directPartner(tx, actor, conversationId)) {
                is MessagingOutcome.Ok -> p.value
                is MessagingOutcome.Err -> return@transaction CallOutcome.Err(fromMessaging(p.failure))
            }
            // Serialize the two people, so two calls placed at the same moment cannot both ring.
            tx.query("SELECT id FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE", actor, partner) { it.getString(1) }
            if (liveCallsOf(tx, setOf(actor, partner), now).isNotEmpty()) return@transaction CallOutcome.Err(CallFailure.Busy)
            tx.execute(
                """INSERT INTO calls (id, conversation_id, caller, callee, media, state, offer_sdp, created_at, caller_seen_at)
                   VALUES (?, ?, ?, ?, ?, 'Ringing', ?, ?, ?)""",
                id, conversationId, actor, partner, r.media, r.offerSdp, now, now
            )
            wake(tx, id, partner, CallEvents.RINGING)
            CallOutcome.Ok(CallChange(find(tx, id)!!, setOf(partner), CallEvents.RINGING))
        }
    }

    suspend fun get(actor: UUID, id: UUID): CallOutcome<CallRow> = db.transaction { tx ->
        val row = mine(tx, actor, id) ?: return@transaction CallOutcome.Err(CallFailure.NotFound)
        CallOutcome.Ok(settle(tx, row, clock.instant()))
    }

    suspend fun history(actor: UUID): List<CallRow> = db.transaction { tx ->
        val now = clock.instant()
        tx.query(
            "SELECT * FROM calls WHERE caller = ? OR callee = ? ORDER BY created_at DESC LIMIT ?",
            actor, actor, CallLimits.HISTORY_LIMIT
        ) { it.toRow() }.map { settle(tx, it, now) }
    }

    suspend fun answer(actor: UUID, id: UUID, answerSdp: String): CallOutcome<CallChange> {
        validSdp(answerSdp)?.let { return it }
        return db.transaction { tx ->
            val now = clock.instant()
            val row = mine(tx, actor, id, forUpdate = true)?.let { settle(tx, it, now) } ?: return@transaction CallOutcome.Err(CallFailure.NotFound)
            if (row.callee != actor) return@transaction CallOutcome.Err(CallFailure.Denied("NotTheCallee"))
            if (row.state != CallStates.RINGING) return@transaction CallOutcome.Err(CallFailure.NotLive(row))
            // Still allowed to talk to them? Leaving the conversation or the shared circle while it rang ends that.
            if (messaging.directPartner(tx, actor, row.conversationId) !is MessagingOutcome.Ok) return@transaction CallOutcome.Err(CallFailure.Denied("NoLongerAllowed"))
            tx.execute(
                """UPDATE calls SET state = 'Active', answer_sdp = ?, offer_sdp = NULL, answered_at = ?, caller_seen_at = ?, callee_seen_at = ?
                   WHERE id = ? AND state = 'Ringing'""",
                answerSdp, now, now, now, id
            )
            CallOutcome.Ok(CallChange(find(tx, id)!!, setOf(row.caller), CallEvents.ANSWERED))
        }
    }

    /**
     * Hanging up, in whatever state the call is in. Before an answer the caller cancels and the callee
     * declines; after it either ends it, or reports that their phone could not connect. Ending a call
     * that has already ended changes nothing — both people hanging up at once is ordinary.
     */
    suspend fun end(actor: UUID, id: UUID, reason: String): CallOutcome<CallChange> {
        if (reason != CallEndReasons.HANGUP && reason != CallEndReasons.FAILED) return invalid("reason must be hangup or failed")
        return db.transaction { tx ->
            val now = clock.instant()
            val row = mine(tx, actor, id, forUpdate = true)?.let { settle(tx, it, now) } ?: return@transaction CallOutcome.Err(CallFailure.NotFound)
            if (!row.live) return@transaction CallOutcome.Ok(CallChange(row, emptySet(), null))
            val next = when {
                row.state == CallStates.RINGING && actor == row.caller -> CallStates.CANCELLED
                row.state == CallStates.RINGING -> CallStates.DECLINED
                reason == CallEndReasons.FAILED -> CallStates.FAILED
                else -> CallStates.ENDED
            }
            close(tx, row, next, now, actor)
            val other = row.other(actor)
            // A call that stopped ringing must stop ringing on a phone that only heard about it by push.
            if (row.state == CallStates.RINGING) wake(tx, id, other, CallEvents.ENDED)
            CallOutcome.Ok(CallChange(find(tx, id)!!, setOf(other), CallEvents.ENDED))
        }
    }

    /** "This phone is still in the call." Twenty-second cadence; sixty seconds of silence from both is Lost. */
    suspend fun heartbeat(actor: UUID, id: UUID): CallOutcome<CallRow> = db.transaction { tx ->
        val now = clock.instant()
        val row = mine(tx, actor, id, forUpdate = true)?.let { settle(tx, it, now) } ?: return@transaction CallOutcome.Err(CallFailure.NotFound)
        if (row.state != CallStates.ACTIVE) return@transaction CallOutcome.Err(CallFailure.NotLive(row))
        val column = if (actor == row.caller) "caller_seen_at" else "callee_seen_at"
        tx.execute("UPDATE calls SET $column = ? WHERE id = ?", now, id)
        CallOutcome.Ok(find(tx, id)!!)
    }

    data class Upkeep(val settled: Int, val deleted: Int)

    suspend fun runUpkeep(): Upkeep = db.transaction { tx ->
        val now = clock.instant()
        val live = tx.query("SELECT * FROM calls WHERE state IN ('Ringing', 'Active') FOR UPDATE") { it.toRow() }
        val settled = live.count { settle(tx, it, now).state != it.state }
        val deleted = tx.execute("DELETE FROM calls WHERE created_at < ?", now.minus(Duration.ofDays(CallLimits.HISTORY_DAYS)))
        Upkeep(settled, deleted)
    }

    // ---- internals --------------------------------------------------------------------------------

    /** Applies the two transitions nobody causes, dated when they became true rather than when noticed. */
    private fun settle(tx: Tx, row: CallRow, now: Instant): CallRow {
        when {
            row.state == CallStates.RINGING && !row.createdAt.plus(ring).isAfter(now) -> {
                close(tx, row, CallStates.MISSED, row.createdAt.plus(ring), by = null)
                wake(tx, row.id, row.callee, CallEvents.ENDED)
            }
            row.state == CallStates.ACTIVE -> {
                val lastSeen = listOfNotNull(row.answeredAt, row.callerSeenAt, row.calleeSeenAt).max()
                if (lastSeen.plus(lostAfter).isAfter(now)) return row
                close(tx, row, CallStates.LOST, lastSeen.plus(lostAfter), by = null)
            }
            else -> return row
        }
        return find(tx, row.id)!!
    }

    /**
     * Ends a call ringing or live between [a] and [b] (a block, 2026-11-29), told to the other phone as an ordinary
     * end. Returns (callId, the other person) for each.
     */
    fun endBetween(tx: Tx, a: UUID, b: UUID, now: Instant): List<Pair<UUID, UUID>> =
        liveCallsOf(tx, setOf(a, b), now).filter { setOf(it.caller, it.callee) == setOf(a, b) }.map { row ->
            close(tx, row, if (row.state == CallStates.RINGING) CallStates.CANCELLED else CallStates.ENDED, now, a)
            wake(tx, row.id, b, CallEvents.ENDED)
            row.id to b
        }

    private fun close(tx: Tx, row: CallRow, state: String, at: Instant, by: UUID?) {
        tx.execute(
            "UPDATE calls SET state = ?, ended_at = ?, ended_by = ?, offer_sdp = NULL, answer_sdp = NULL WHERE id = ? AND state = ?",
            state, at, by, row.id, row.state
        )
    }

    private fun liveCallsOf(tx: Tx, accounts: Set<UUID>, now: Instant): List<CallRow> {
        val list = accounts.toList()
        val a = list[0]
        val b = list.getOrElse(1) { a }
        return tx.query(
            "SELECT * FROM calls WHERE state IN ('Ringing', 'Active') AND (caller IN (?, ?) OR callee IN (?, ?)) FOR UPDATE",
            a, b, a, b
        ) { it.toRow() }.map { settle(tx, it, now) }.filter { it.live }
    }

    /** A push wake-up through the outbox: the call's id and the recipient, nothing else. */
    private fun wake(tx: Tx, callId: UUID, recipient: UUID, event: String) {
        outbox.append(tx, AGGREGATE, callId.toString(), "Call.$event", buildJsonObject { put("recipient", recipient.toString()); put("event", event) }.toString())
    }

    private fun mine(tx: Tx, actor: UUID, id: UUID, forUpdate: Boolean = false): CallRow? =
        find(tx, id, forUpdate)?.takeIf { it.caller == actor || it.callee == actor }

    private fun find(tx: Tx, id: UUID, forUpdate: Boolean = false): CallRow? =
        tx.queryOne("SELECT * FROM calls WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toRow() }

    private fun ResultSet.toRow() = CallRow(
        id = getObject("id", UUID::class.java),
        conversationId = getObject("conversation_id", UUID::class.java),
        caller = getObject("caller", UUID::class.java),
        callee = getObject("callee", UUID::class.java),
        media = getString("media"),
        state = getString("state"),
        offerSdp = getString("offer_sdp"),
        answerSdp = getString("answer_sdp"),
        createdAt = instant("created_at"),
        answeredAt = instantOrNull("answered_at"),
        endedAt = instantOrNull("ended_at"),
        endedBy = getObject("ended_by", UUID::class.java),
        callerSeenAt = instantOrNull("caller_seen_at"),
        calleeSeenAt = instantOrNull("callee_seen_at")
    )

    private fun fromMessaging(f: MessagingFailure): CallFailure = when (f) {
        is MessagingFailure.NotFound -> CallFailure.NotFound
        is MessagingFailure.Invalid -> CallFailure.Invalid(f.reason, f.message)
        is MessagingFailure.Denied -> CallFailure.Denied(f.reason)
        is MessagingFailure.Conflict -> CallFailure.Denied(f.reason)
    }

    private fun validSdp(sdp: String): CallOutcome<Nothing>? = when {
        sdp.isBlank() -> invalid("A session description is required")
        sdp.length > CallLimits.MAX_SDP_CHARS -> invalid("The session description is too long")
        !sdp.startsWith("v=0") -> invalid("That is not a session description")
        else -> null
    }

    private fun invalid(message: String) = CallOutcome.Err(CallFailure.Invalid("CallMalformed", message))

    private fun uuid(s: String) = runCatching { UUID.fromString(s) }.getOrNull()

    companion object {
        const val AGGREGATE = "Call"
    }
}
