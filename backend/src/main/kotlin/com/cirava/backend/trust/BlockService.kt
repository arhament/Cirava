package com.cirava.backend.trust

import com.cirava.backend.accounts.AuditKind
import com.cirava.backend.accounts.AuditLog
import com.cirava.backend.accounts.ProfileService
import com.cirava.backend.calls.CallService
import com.cirava.backend.location.LocationService
import com.cirava.backend.persistence.Db
import com.cirava.contract.v1.BlockedPersonDto
import java.time.Clock
import java.util.UUID

/**
 * Blocking (docs/security/blocking-policy.md, approved 2026-11-29).
 *
 * A block is one row. What it changes everywhere else is read from that row at the point of each decision (messages,
 * calls, photos, new grants, invitations), so an old app, another phone or a direct request meets the same refusal.
 * What it changes **once**, in the same transaction, is listed in the dialog the blocker confirmed: the blocker's own
 * location grants to that person end (B9, through the normal revoke path: audited, the viewer told) and a call
 * ringing or live between the two ends. Nothing about circles, roles, safety alerts or the other person's own grants
 * changes. The blocked person is not told.
 */
class BlockService(
    private val db: Db,
    private val clock: Clock,
    private val profiles: ProfileService,
    private val locations: LocationService,
    private val calls: CallService
) {
    sealed interface Outcome {
        /** [endedGrants]: (circle, recipient) of the location grants this block ended, for the realtime nudge. */
        data class Blocked(val stoppedSharingIn: Int, val endedGrants: List<Pair<UUID, UUID>>, val endedCalls: List<Pair<UUID, UUID>>) : Outcome
        data object Unblocked : Outcome
        data class Invalid(val message: String) : Outcome
        data object NotFound : Outcome
    }

    suspend fun block(actor: UUID, other: UUID): Outcome {
        if (actor == other) return Outcome.Invalid("You can't block yourself.")
        return db.transaction { tx ->
            val now = clock.instant()
            // Only somebody this person can see, or has a conversation with, can be blocked: no probing ids.
            val known = profiles.canSee(tx, actor, other) || tx.queryOne(
                """SELECT 1 FROM conversation_members a JOIN conversation_members b ON a.conversation_id = b.conversation_id
                   WHERE a.account_id = ? AND b.account_id = ? LIMIT 1""", actor, other
            ) { it.getInt(1) } != null || BlockStore.blocks(tx, actor, other)
            if (!known) return@transaction Outcome.NotFound
            val inserted = tx.execute("INSERT INTO blocks (blocker_id, blocked_id, created_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", actor, other, now)
            if (inserted == 0) return@transaction Outcome.Blocked(0, emptyList(), emptyList())
            val ended = locations.revokeAllTo(tx, actor, other, now)
            val endedCalls = calls.endBetween(tx, actor, other, now)
            AuditLog.record(tx, actor, AuditKind.PersonBlocked, now)
            Outcome.Blocked(ended.size, ended, endedCalls)
        }
    }

    suspend fun unblock(actor: UUID, other: UUID): Outcome = db.transaction { tx ->
        val removed = tx.execute("DELETE FROM blocks WHERE blocker_id = ? AND blocked_id = ?", actor, other)
        if (removed > 0) AuditLog.record(tx, actor, AuditKind.PersonUnblocked, clock.instant())
        Outcome.Unblocked
    }

    /** The people [actor] blocked, newest first, each named only while [actor] may still see the name. */
    suspend fun list(actor: UUID): List<BlockedPersonDto> = db.read { tx ->
        tx.query("SELECT blocked_id, created_at FROM blocks WHERE blocker_id = ? ORDER BY created_at DESC", actor) {
            it.getObject("blocked_id", UUID::class.java) to it.getTimestamp("created_at").toInstant()
        }.map { (id, since) -> BlockedPersonDto(id.toString(), profiles.nameFor(tx, actor, id), since) }
    }
}
