package com.cirava.backend.events

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.metrics.LongCounter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.min
import kotlin.math.pow

/**
 * The transactional outbox (docs/adr/0035): an event about a state change is written
 * **in the same transaction** as the change, so the two commit or roll back together.
 * A dispatcher then delivers pending events to a [OutboxSink] with bounded, backed-off
 * retries and parks what keeps failing as `failed` for a human — nothing is ever lost
 * silently. Payloads carry identifiers, never bodies, positions or secrets.
 */
data class OutboxEvent(
    val id: UUID,
    val aggregateType: String,
    val aggregateId: String,
    val eventType: String,
    /** JSON of identifiers only. */
    val payload: String,
    val createdAt: Instant,
    val availableAt: Instant,
    val attempts: Int,
    val status: Status,
    val lastError: String?,
    val dispatchedAt: Instant?
) {
    enum class Status { pending, dispatched, failed }
}

/** Where a dispatched event goes: push fan-out in 11e, anything durable later. Must be idempotent by [OutboxEvent.id]. */
fun interface OutboxSink {
    suspend fun dispatch(event: OutboxEvent)
}

/**
 * What happens once a transaction that appended events has committed (docs/adr/0036):
 * the dispatcher is nudged so delivery does not wait for the next poll — and on a
 * platform that only grants CPU while a request is in flight, the nudge runs the pass
 * before the request answers. Replaceable so tests can bind any behaviour, including none.
 */
fun interface OutboxNudge {
    suspend fun afterCommit()

    companion object {
        val NONE = OutboxNudge { }
    }
}

/** A nudge whose target is bound after construction: the writer exists before the dispatcher does. */
class LateBoundNudge : OutboxNudge {
    @Volatile var target: OutboxNudge = OutboxNudge.NONE
    override suspend fun afterCommit() = target.afterCommit()
}

/** Writes an event on the caller's transaction and arranges the nudge for after its commit. */
class OutboxWriter(private val clock: Clock = Clock.systemUTC(), private val nudge: OutboxNudge = OutboxNudge.NONE) {
    fun append(tx: Tx, aggregateType: String, aggregateId: String, eventType: String, payloadJson: String): UUID {
        require(aggregateType.length in 1..64 && eventType.length in 1..64 && aggregateId.length in 1..128)
        require(payloadJson.length <= 8_192) { "outbox payloads are identifiers, not documents" }
        val id = UUID.randomUUID()
        tx.execute(
            """INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, created_at, available_at, attempts, status)
               VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, 0, 'pending')""",
            id, aggregateType, aggregateId, eventType, payloadJson, clock.instant(), clock.instant()
        )
        tx.afterCommit { nudge.afterCommit() }
        return id
    }
}

/**
 * Polls for pending events and delivers them. Several instances may run at once: rows
 * are claimed with `FOR UPDATE SKIP LOCKED` inside a transaction, so no event is
 * delivered twice by concurrent dispatchers, and a crash mid-delivery leaves the row
 * pending for the next pass (sinks must therefore be idempotent by event id).
 */
class OutboxDispatcher(
    private val db: Db,
    private val sink: OutboxSink,
    private val batchSize: Int,
    private val maxAttempts: Int,
    private val clock: Clock = Clock.systemUTC(),
    telemetry: OpenTelemetry = OpenTelemetry.noop()
) {
    private val log = LoggerFactory.getLogger(OutboxDispatcher::class.java)
    private val meter = telemetry.getMeter("cirava.outbox")
    private val dispatched: LongCounter = meter.counterBuilder("cirava.outbox.dispatched").build()
    private val failures: LongCounter = meter.counterBuilder("cirava.outbox.failures").build()
    private val deadLettered: LongCounter = meter.counterBuilder("cirava.outbox.dead_lettered").build()

    /** One pass. Returns how many events were attempted. */
    suspend fun dispatchOnce(): Int {
        val claimed = db.transaction { tx ->
            tx.query(
                """SELECT id, aggregate_type, aggregate_id, event_type, payload::text AS payload, created_at, available_at, attempts, status, last_error, dispatched_at
                   FROM outbox_events
                   WHERE status = 'pending' AND available_at <= ?
                   ORDER BY created_at
                   LIMIT ?
                   FOR UPDATE SKIP LOCKED""",
                clock.instant(), batchSize
            ) { rs -> rs.toEvent() }.also { events ->
                // Mark the claim inside the same transaction so a concurrent dispatcher does not re-read them
                // before delivery finishes: attempts counts claims, and available_at moves out a lease.
                events.forEach { e ->
                    tx.execute(
                        "UPDATE outbox_events SET attempts = attempts + 1, available_at = ? WHERE id = ?",
                        clock.instant().plus(LEASE), e.id
                    )
                }
            }
        }
        for (event in claimed) {
            val attempt = event.attempts + 1
            try {
                sink.dispatch(event)
                db.transaction { tx -> tx.execute("UPDATE outbox_events SET status = 'dispatched', dispatched_at = ?, last_error = NULL WHERE id = ?", clock.instant(), event.id) }
                dispatched.add(1)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failures.add(1)
                val reason = (t::class.simpleName ?: "Error") + (t.message?.let { ": " + it.take(200) } ?: "")
                if (attempt >= maxAttempts) {
                    deadLettered.add(1)
                    log.error("outbox.dead_lettered id={} type={} attempts={} reason={}", event.id, event.eventType, attempt, reason)
                    db.transaction { tx -> tx.execute("UPDATE outbox_events SET status = 'failed', last_error = ? WHERE id = ?", reason, event.id) }
                } else {
                    val backoff = backoff(attempt)
                    log.warn("outbox.retry id={} type={} attempt={} in={}s reason={}", event.id, event.eventType, attempt, backoff.seconds, reason)
                    db.transaction { tx -> tx.execute("UPDATE outbox_events SET available_at = ?, last_error = ? WHERE id = ?", clock.instant().plus(backoff), reason, event.id) }
                }
            }
        }
        return claimed.size
    }

    private val kicks = Channel<Unit>(Channel.CONFLATED)

    /** Wakes the polling loop now instead of at the next interval. Cheap; safe from any coroutine. */
    fun kick() { kicks.trySend(Unit) }

    /**
     * The nudge for a platform that grants CPU only while a request is in flight (Cloud Run
     * with request-based billing, docs/adr/0036): one pass in the caller's coroutine, bounded by
     * [timeout], so the wake-up has left the building before the request answers. A pass that
     * fails or runs out of time is logged and left to the loop; the request is never failed by it.
     */
    fun inlineNudge(timeout: Duration): OutboxNudge = OutboxNudge {
        try {
            if (withTimeoutOrNull(timeout.toMillis()) { dispatchOnce() } == null) log.warn("outbox.inline_timeout after={}ms", timeout.toMillis())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.error("outbox.inline_failed reason={}", t.toString())
        }
    }

    /** Runs [dispatchOnce] until the scope is cancelled; an idle pass waits [pollInterval] or a [kick]. */
    fun start(scope: CoroutineScope, pollInterval: Duration): Job = scope.launch {
        while (isActive) {
            val n = try { dispatchOnce() } catch (e: CancellationException) { throw e } catch (t: Throwable) {
                log.error("outbox.pass_failed reason={}", t.toString()); 0
            }
            if (n == 0) withTimeoutOrNull(pollInterval.toMillis()) { kicks.receive() }
        }
    }

    companion object {
        /** How long a claimed row is invisible to other dispatchers while a delivery is in flight. */
        val LEASE: Duration = Duration.ofSeconds(30)

        /** 2, 4, 8 … seconds, capped at ten minutes. */
        fun backoff(attempt: Int): Duration = Duration.ofSeconds(min(600.0, 2.0.pow(attempt.coerceIn(1, 20))).toLong())

        fun java.sql.ResultSet.toEvent() = OutboxEvent(
            id = getObject("id", UUID::class.java),
            aggregateType = getString("aggregate_type"),
            aggregateId = getString("aggregate_id"),
            eventType = getString("event_type"),
            payload = getString("payload"),
            createdAt = instant("created_at"),
            availableAt = instant("available_at"),
            attempts = getInt("attempts"),
            status = OutboxEvent.Status.valueOf(getString("status")),
            lastError = getString("last_error"),
            dispatchedAt = instantOrNull("dispatched_at")
        )
    }
}

/**
 * How long a delivered event is kept (docs/adr/0051): long enough to investigate a delivery, not long
 * enough to become a history of who did what. A dead-lettered event is kept longer, for the operator.
 */
object OutboxRetention {
    val DISPATCHED: Duration = Duration.ofDays(7)
    val FAILED: Duration = Duration.ofDays(30)

    fun prune(tx: Tx, now: java.time.Instant): Int =
        tx.execute("DELETE FROM outbox_events WHERE status = 'dispatched' AND dispatched_at < ?", now.minus(DISPATCHED)) +
            tx.execute("DELETE FROM outbox_events WHERE status = 'failed' AND created_at < ?", now.minus(FAILED))
}
