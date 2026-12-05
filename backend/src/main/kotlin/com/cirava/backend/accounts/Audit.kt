package com.cirava.backend.accounts

import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import java.time.Instant
import java.util.UUID

/**
 * The person's own security history (docs/adr/0033): what happened to their account,
 * from which of their devices, by which method. Written in the same transaction as
 * the change it describes. It never records an address, a user agent or another
 * person; it is shown back to the account holder and to nobody else.
 */
enum class AuditKind {
    AccountCreated, SignedIn, SignedOut, SessionRevoked, SessionsRevokedAll, RefreshReuseDetected,
    PasskeyAdded, PasskeyRemoved, PasskeyRenamed, DeletionRequested, DeletionCancelled, AccountLocked,
    /** The account blocked or unblocked somebody (2026-11-29). Who is not recorded here; the block row says it. */
    PersonBlocked,
    PersonUnblocked,
    /** The account accepted a version of the terms of use (2026-11-29); `method` holds the version. */
    TermsAccepted,
    /** A refresh with a token replaced moments ago while its successor was in use: refused, nothing changed (audit L1). */
    RefreshRefused
}

data class AuditEvent(val kind: AuditKind, val at: Instant, val deviceId: String?, val method: String?, val sessionId: UUID?)

object AuditLog {
    fun record(tx: Tx, accountId: UUID, kind: AuditKind, at: Instant, deviceId: String? = null, method: String? = null, sessionId: UUID? = null) {
        tx.execute(
            "INSERT INTO audit_events (id, account_id, kind, at, device_id, method, session_id) VALUES (?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID(), accountId, kind, at, deviceId, method, sessionId
        )
    }

    fun recent(tx: Tx, accountId: UUID, limit: Int = 50): List<AuditEvent> =
        tx.query("SELECT kind, at, device_id, method, session_id FROM audit_events WHERE account_id = ? ORDER BY at DESC, seq DESC LIMIT ?", accountId, limit) { rs ->
            AuditEvent(AuditKind.valueOf(rs.getString("kind")), rs.instant("at"), rs.getString("device_id"), rs.getString("method"), rs.getObject("session_id", UUID::class.java))
        }
}
