package com.cirava.backend.trust

import com.cirava.backend.persistence.Tx
import java.util.UUID

/** Reads of the block table every enforcement point shares (2026-11-29). */
object BlockStore {
    /** Whether either of the two blocked the other. */
    fun between(tx: Tx, a: UUID, b: UUID): Boolean =
        tx.queryOne("SELECT 1 FROM blocks WHERE (blocker_id = ? AND blocked_id = ?) OR (blocker_id = ? AND blocked_id = ?) LIMIT 1", a, b, b, a) { it.getInt(1) } != null

    /** Whether [blocker] blocked [blocked] (one direction). */
    fun blocks(tx: Tx, blocker: UUID, blocked: UUID): Boolean =
        tx.queryOne("SELECT 1 FROM blocks WHERE blocker_id = ? AND blocked_id = ?", blocker, blocked) { it.getInt(1) } != null
}
