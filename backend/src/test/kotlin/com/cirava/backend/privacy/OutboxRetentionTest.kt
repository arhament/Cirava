package com.cirava.backend.privacy

import com.cirava.backend.events.OutboxRetention
import com.cirava.backend.testing.TestInfra
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Delivered events are machinery, not history (docs/adr/0051): a week once delivered, a month dead-lettered, pending kept. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRetentionTest {
    private val db = TestInfra.openDb()
    private val now = Instant.parse("2026-10-30T12:00:00Z")

    @AfterAll
    fun close() = db.close()

    private fun insert(tx: com.cirava.backend.persistence.Tx, status: String, createdAgo: Duration, dispatchedAgo: Duration?): UUID = UUID.randomUUID().also { id ->
        tx.execute(
            """INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, created_at, available_at, attempts, status, dispatched_at)
               VALUES (?, 'Test', 'x', 'Test', '{}'::jsonb, ?, ?, 0, ?, ?)""",
            id, now.minus(createdAgo), now.minus(createdAgo), status, dispatchedAgo?.let { now.minus(it) }
        )
    }

    @Test
    fun `old delivered and old dead events go, pending and recent ones stay`() = runBlocking {
        TestInfra.clear(db)
        val kept = db.transaction { tx ->
            listOf(
                insert(tx, "dispatched", Duration.ofDays(6), Duration.ofDays(6)),
                insert(tx, "failed", Duration.ofDays(29), null),
                insert(tx, "pending", Duration.ofDays(60), null)
            )
        }
        db.transaction { tx ->
            insert(tx, "dispatched", Duration.ofDays(9), Duration.ofDays(8))
            insert(tx, "failed", Duration.ofDays(31), null)
        }
        assertEquals(2, db.transaction { tx -> OutboxRetention.prune(tx, now) })
        val left = db.read { tx -> tx.query("SELECT id FROM outbox_events WHERE aggregate_type = 'Test'") { it.getObject(1, UUID::class.java) } }
        assertEquals(kept.toSet(), left.toSet())
    }
}
