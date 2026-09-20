package com.cirava.backend.events

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.backend.testing.MutableClock
import com.cirava.backend.testing.TestInfra
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicInteger

/**
 * The transactional outbox against a real database (docs/adr/0035): atomic with the
 * state it describes, delivered exactly once across concurrent dispatchers, retried
 * with backoff, and parked — never dropped — when a sink keeps failing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxTest {
    private val db: Db = TestInfra.openDb()
    private val clock = MutableClock()
    private val writer = OutboxWriter(clock)

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(db) } }

    @AfterAll
    fun close() = db.close()

    private class Row(val status: String, val attempts: Int, val availableAt: java.time.Instant, val lastError: String?, val dispatchedAt: java.time.Instant?)

    private suspend fun row(id: UUID): Row = db.read { tx ->
        tx.queryOne("SELECT status, attempts, available_at, last_error, dispatched_at FROM outbox_events WHERE id = ?", id) { rs ->
            Row(rs.getString("status"), rs.getInt("attempts"), rs.instant("available_at"), rs.getString("last_error"), rs.instantOrNull("dispatched_at"))
        }
    }!!

    private suspend fun append(type: String = "InvitationCreated", aggregateId: String = "inv-1"): UUID =
        db.transaction { tx -> writer.append(tx, "Invitation", aggregateId, type, """{"invitationId":"$aggregateId"}""") }

    @Test
    fun `an event rolls back with the transaction it was written in`() = runBlocking<Unit> {
        val thrown = assertThrows<IllegalStateException> {
            db.transaction { tx ->
                writer.append(tx, "Circle", "c-1", "CircleCreated", """{"circleId":"c-1"}""")
                tx.execute("INSERT INTO idempotency_keys (scope, idem_key, request_hash, created_at, expires_at) VALUES ('s', 'rollback-key', ?, now(), now())", "0".repeat(64))
                error("the business operation failed after writing its event")
            }
        }
        assertTrue(thrown.message!!.contains("failed"))
        val events = db.read { tx -> tx.queryOne("SELECT count(*) FROM outbox_events") { rs -> rs.getLong(1) } }
        val keys = db.read { tx -> tx.queryOne("SELECT count(*) FROM idempotency_keys WHERE idem_key = 'rollback-key'") { rs -> rs.getLong(1) } }
        assertEquals(0L to 0L, events to keys)
    }

    @Test
    fun `payloads are identifiers, bounded at write time`() = runBlocking<Unit> {
        assertThrows<IllegalArgumentException> { db.transaction { tx -> writer.append(tx, "Circle", "c-1", "X", "{\"blob\":\"" + "x".repeat(9_000) + "\"}") } }
        assertThrows<IllegalArgumentException> { db.transaction { tx -> writer.append(tx, "", "c-1", "X", "{}") } }
        assertThrows<IllegalArgumentException> { db.transaction { tx -> writer.append(tx, "Circle", "c-1", "T".repeat(65), "{}") } }
        assertEquals(0L, db.read { tx -> tx.queryOne("SELECT count(*) FROM outbox_events") { rs -> rs.getLong(1) } })
    }

    @Test
    fun `a pending event is delivered once and marked dispatched with the clock's time`() = runBlocking<Unit> {
        val id = append()
        val seen = mutableListOf<OutboxEvent>()
        val dispatcher = OutboxDispatcher(db, { seen += it }, batchSize = 10, maxAttempts = 3, clock = clock)

        assertEquals(1, dispatcher.dispatchOnce())
        assertEquals(0, dispatcher.dispatchOnce())

        val event = seen.single()
        assertEquals(id, event.id)
        assertEquals("Invitation" to "InvitationCreated", event.aggregateType to event.eventType)
        assertEquals("""{"invitationId": "inv-1"}""", event.payload)
        assertEquals(0, event.attempts) // what the sink saw: the attempt count before this claim
        val r = row(id)
        assertEquals("dispatched", r.status)
        assertEquals(1, r.attempts)
        assertEquals(clock.instant(), r.dispatchedAt)
        assertNull(r.lastError)
    }

    @Test
    fun `events are delivered in creation order and in batches`() = runBlocking<Unit> {
        val ids = (1..25).map { i -> clock.advance(1); append(aggregateId = "inv-$i") }
        val seen = mutableListOf<UUID>()
        val dispatcher = OutboxDispatcher(db, { seen += it.id }, batchSize = 10, maxAttempts = 3, clock = clock)
        assertEquals(listOf(10, 10, 5, 0), listOf(dispatcher.dispatchOnce(), dispatcher.dispatchOnce(), dispatcher.dispatchOnce(), dispatcher.dispatchOnce()))
        assertEquals(ids, seen)
    }

    @Test
    fun `a failing sink backs off exponentially then dead-letters at the attempt limit`() = runBlocking<Unit> {
        val id = append()
        val calls = AtomicInteger()
        val dispatcher = OutboxDispatcher(db, { calls.incrementAndGet(); throw IllegalStateException("push provider down") }, batchSize = 10, maxAttempts = 3, clock = clock)

        assertEquals(1, dispatcher.dispatchOnce())
        row(id).let { r ->
            assertEquals("pending", r.status)
            assertEquals(1, r.attempts)
            assertEquals(clock.instant().plusSeconds(2), r.availableAt)
            assertEquals("IllegalStateException: push provider down", r.lastError)
        }
        assertEquals(0, dispatcher.dispatchOnce(), "not yet due")
        clock.advance(2)
        assertEquals(1, dispatcher.dispatchOnce())
        row(id).let { r -> assertEquals(2, r.attempts); assertEquals(clock.instant().plusSeconds(4), r.availableAt) }
        clock.advance(4)
        assertEquals(1, dispatcher.dispatchOnce())
        row(id).let { r ->
            assertEquals("failed", r.status)
            assertEquals(3, r.attempts)
            assertNull(r.dispatchedAt)
            assertNotNull(r.lastError)
        }
        clock.advance(3_600)
        assertEquals(0, dispatcher.dispatchOnce(), "dead-lettered events are never retried automatically")
        assertEquals(3, calls.get())
    }

    @Test
    fun `backoff is bounded`() {
        assertEquals(Duration.ofSeconds(2), OutboxDispatcher.backoff(1))
        assertEquals(Duration.ofSeconds(256), OutboxDispatcher.backoff(8))
        assertEquals(Duration.ofSeconds(600), OutboxDispatcher.backoff(10))
        assertEquals(Duration.ofSeconds(600), OutboxDispatcher.backoff(40))
        assertEquals(Duration.ofSeconds(2), OutboxDispatcher.backoff(0))
    }

    @Test
    fun `a claimed event is invisible to another dispatcher while its delivery is in flight`() = runBlocking<Unit> {
        val id = append()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = AtomicInteger()
        val slow = OutboxDispatcher(db, { started.complete(Unit); release.await(); delivered.incrementAndGet() }, batchSize = 10, maxAttempts = 3, clock = clock)
        val other = OutboxDispatcher(db, { delivered.incrementAndGet() }, batchSize = 10, maxAttempts = 3, clock = clock)

        val inFlight = async(Dispatchers.Default) { slow.dispatchOnce() }
        withTimeout(10_000) { started.await() }
        assertEquals(0, other.dispatchOnce(), "the lease hides the row")
        assertEquals("pending" to 1, row(id).let { it.status to it.attempts })
        release.complete(Unit)
        assertEquals(1, withTimeout(10_000) { inFlight.await() })
        assertEquals(1, delivered.get())
        assertEquals("dispatched", row(id).status)
    }

    @Test
    fun `a delivery abandoned mid-flight becomes visible again when its lease expires`() = runBlocking<Unit> {
        val id = append()
        // A dispatcher that died after claiming leaves exactly this: attempts bumped, available_at leased.
        db.transaction { tx -> tx.execute("UPDATE outbox_events SET attempts = 1, available_at = ? WHERE id = ?", clock.instant().plus(OutboxDispatcher.LEASE), id) }
        val seen = AtomicInteger()
        val dispatcher = OutboxDispatcher(db, { seen.incrementAndGet() }, batchSize = 10, maxAttempts = 3, clock = clock)
        assertEquals(0, dispatcher.dispatchOnce())
        clock.advance(OutboxDispatcher.LEASE.seconds + 1)
        assertEquals(1, dispatcher.dispatchOnce())
        assertEquals(1, seen.get())
        assertEquals("dispatched" to 2, row(id).let { it.status to it.attempts })
    }

    @Test
    fun `concurrent dispatchers never deliver the same event twice`() = runBlocking<Unit> {
        val total = 120
        repeat(total) { i -> append(aggregateId = "inv-$i") }
        val deliveries = ConcurrentHashMap<UUID, AtomicInteger>()
        val sink = OutboxSink { e -> deliveries.computeIfAbsent(e.id) { AtomicInteger() }.incrementAndGet() }
        val dispatchers = List(4) { OutboxDispatcher(db, sink, batchSize = 7, maxAttempts = 3, clock = clock) }

        withTimeout(60_000) {
            dispatchers.map { d ->
                async(Dispatchers.Default) {
                    var idle = 0
                    while (idle < 3) { if (d.dispatchOnce() == 0) idle++ else idle = 0 }
                }
            }.awaitAll()
        }

        assertEquals(total, deliveries.size)
        assertTrue(deliveries.values.all { it.get() == 1 }, "some event was delivered more than once")
        val pending = db.read { tx -> tx.queryOne("SELECT count(*) FROM outbox_events WHERE status <> 'dispatched'") { rs -> rs.getLong(1) } }
        assertEquals(0L, pending)
    }

    @Test
    fun `the nudge runs after a commit that appended an event, never after a rollback`() = runBlocking<Unit> {
        val nudges = AtomicInteger()
        val nudged = OutboxWriter(clock) { nudges.incrementAndGet() }
        db.transaction { tx -> nudged.append(tx, "Circle", "c-1", "CircleCreated", """{"circleId":"c-1"}"""); nudged.append(tx, "Circle", "c-1", "CircleUpdated", """{"circleId":"c-1"}""") }
        assertEquals(2, nudges.get(), "once per append, after the commit")
        assertThrows<IllegalStateException> { db.transaction { tx -> nudged.append(tx, "Circle", "c-2", "CircleCreated", """{"circleId":"c-2"}"""); error("refused") } }
        assertEquals(2, nudges.get(), "a rolled-back event announces nothing")
        db.transaction { tx -> tx.queryOne("SELECT 1") { rs -> rs.getInt(1) } }
        assertEquals(2, nudges.get(), "a transaction without an event nudges nothing")
        assertThrows<IllegalStateException> { db.read { tx -> tx.afterCommit { } } }
    }

    @Test
    fun `an inline nudge delivers the event before the appending call returns`() = runBlocking<Unit> {
        val delivered = CopyOnWriteArrayList<UUID>()
        val dispatcher = OutboxDispatcher(db, { delivered += it.id }, batchSize = 10, maxAttempts = 3, clock = clock)
        val inline = OutboxWriter(clock, dispatcher.inlineNudge(Duration.ofSeconds(5)))
        val id = db.transaction { tx -> inline.append(tx, "Circle", "c-1", "CircleCreated", """{"circleId":"c-1"}""") }
        assertEquals(listOf(id), delivered, "delivered inside the call, not by a poll")
        assertEquals("dispatched", row(id).status)
        assertEquals(0, dispatcher.dispatchOnce())
    }

    @Test
    fun `a kick wakes an idle loop before its poll interval`() = runBlocking<Unit> {
        val delivered = CompletableDeferred<UUID>()
        val dispatcher = OutboxDispatcher(db, { delivered.complete(it.id) }, batchSize = 10, maxAttempts = 3, clock = clock)
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Default + kotlinx.coroutines.SupervisorJob())
        val job = dispatcher.start(scope, pollInterval = Duration.ofHours(1))
        try {
            val kicked = OutboxWriter(clock) { dispatcher.kick() }
            val id = db.transaction { tx -> kicked.append(tx, "Circle", "c-1", "CircleCreated", """{"circleId":"c-1"}""") }
            assertEquals(id, withTimeout(10_000) { delivered.await() }, "an hour-long poll would never have got here")
        } finally {
            job.cancel(); scope.cancel()
        }
    }
}
