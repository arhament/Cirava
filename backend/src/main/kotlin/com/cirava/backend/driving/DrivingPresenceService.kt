package com.cirava.backend.driving

import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.instantOrNull
import com.cirava.contract.v1.DrivingReasons
import com.cirava.contract.v1.MemberDrivingDto
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Driving mode, shared with one circle across phones (2026-10-31).
 *
 * ## Consent
 *
 * ADR 0046 kept driving reads self-scoped because the share grant had no server table, so nothing
 * could authorize a cross-member read. This is that table, and the grant is the person's own act:
 * only they write their row, only to a circle they are an active member of, and only the circle's
 * other *active* members read it. Leaving the circle ends it the same way, because the read joins
 * live membership rather than trusting the row. What crosses is the fact and its start — never
 * where, how fast, or how a drive went.
 */
class DrivingPresenceService(private val db: Db, private val outbox: OutboxWriter, private val clock: Clock) {

    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val reason: String) : Outcome<Nothing>
    }

    /** Replaces the person's presence. Tells the circles that gained or lost something to refresh. */
    suspend fun put(actor: UUID, circleId: UUID?, active: Boolean, since: Instant?): Outcome<Unit> {
        if (active != (since != null)) return Outcome.Refused(DrivingReasons.MALFORMED)
        val now = clock.instant()
        if (since != null && since.isAfter(now.plusSeconds(MAX_CLOCK_SKEW_SECONDS))) return Outcome.Refused(DrivingReasons.MALFORMED)
        return db.transaction { tx ->
            if (circleId != null && !isActiveMember(tx, circleId, actor)) return@transaction Outcome.Refused(DrivingReasons.NOT_A_MEMBER)
            val before = tx.queryOne("SELECT circle_id, active FROM driving_presence WHERE account_id = ?", actor) { rs ->
                rs.getObject("circle_id", UUID::class.java) to rs.getBoolean("active")
            }
            tx.execute(
                """INSERT INTO driving_presence (account_id, circle_id, active, since, updated_at) VALUES (?, ?, ?, ?, ?)
                   ON CONFLICT (account_id) DO UPDATE SET circle_id = EXCLUDED.circle_id, active = EXCLUDED.active,
                       since = EXCLUDED.since, updated_at = EXCLUDED.updated_at""",
                actor, circleId, active, since, now
            )
            // Identifiers only, as every outbox payload: the circle's phones refresh and read it themselves.
            val (oldCircle, wasActive) = before ?: (null to false)
            val changed = oldCircle != circleId || (circleId != null && wasActive != active)
            if (changed) {
                setOfNotNull(oldCircle, circleId).forEach { c ->
                    outbox.append(tx, "Circle", c.toString(), "DrivingPresenceChanged", """{"circleId":"$c","member":"$actor"}""")
                }
            }
            Outcome.Ok(Unit)
        }
    }

    /**
     * The other active members of [circleId] who share their driving mode with it. Null when the reader
     * is not an active member — the caller answers that as not found, never as an empty circle.
     */
    suspend fun forCircle(reader: UUID, circleId: UUID): List<MemberDrivingDto>? = db.read { tx ->
        if (!isActiveMember(tx, circleId, reader)) return@read null
        tx.query(
            """SELECT p.account_id, p.active, p.since FROM driving_presence p
               JOIN memberships m ON m.circle_id = p.circle_id AND m.account_id = p.account_id AND m.state = 'Active'
               WHERE p.circle_id = ? AND p.account_id <> ? ORDER BY p.account_id""",
            circleId, reader
        ) { rs ->
            MemberDrivingDto(rs.getObject("account_id", UUID::class.java).toString(), rs.getBoolean("active"), rs.instantOrNull("since"))
        }
    }

    private fun isActiveMember(tx: com.cirava.backend.persistence.Tx, circleId: UUID, account: UUID): Boolean = tx.queryOne(
        """SELECT 1 FROM memberships m JOIN circles c ON c.id = m.circle_id
           WHERE m.circle_id = ? AND m.account_id = ? AND m.state = 'Active' AND c.lifecycle = 'active'""",
        circleId, account
    ) { true } ?: false

    private companion object {
        /** A phone's clock a little ahead of the server's is ordinary; a start an hour in the future is a bug. */
        const val MAX_CLOCK_SKEW_SECONDS = 300L
    }
}
