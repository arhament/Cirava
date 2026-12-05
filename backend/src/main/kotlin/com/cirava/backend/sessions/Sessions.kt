package com.cirava.backend.sessions

import com.cirava.backend.accounts.AccountRepository
import com.cirava.backend.accounts.AccountState
import com.cirava.backend.accounts.AuditKind
import com.cirava.backend.accounts.AuditLog
import com.cirava.backend.accounts.DeviceRepository
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.infrastructure.Tokens
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.contract.v1.WireReasons
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Sessions (docs/adr/0033): one row per signed-in device, carrying a short-lived
 * access token and a rotating refresh token, both stored as hashes. The server is the
 * authority on validity: an ordinary request presents the access token and is answered
 * from this table, so a revocation takes effect on the very next call — there is no
 * signed token whose lifetime outlives the decision.
 *
 * Refresh rotation: every refresh retires the presented token and issues a new pair.
 * What the retired token means when it comes back depends on whether the new pair has
 * been used (docs/security/2026-12-refresh-reuse-signout.md):
 *  - not yet used: the answer that carried it was lost (a timeout, a dropped network, a
 *    caller that stopped waiting, a process killed mid-call) and the phone is retrying
 *    with the only token it has, however late. Rotate again; the unseen pair is dropped.
 *  - used, within a short leeway: a stale caller on the same install. Refuse without
 *    rotating and without revoking — nobody is handed a pair and nobody is signed out.
 *  - used, beyond the leeway, or from another device: a copy exists. Revoke the session.
 */
data class SessionRecord(
    val id: UUID,
    val accountId: UUID,
    val deviceId: String,
    val method: String,
    val createdAt: Instant,
    val lastSeenAt: Instant,
    val accessExpiresAt: Instant,
    val refreshExpiresAt: Instant,
    val refreshGeneration: Int,
    val revokedAt: Instant?,
    val revokedReason: String?,
    /** When the pair from the latest rotation was first used; null until then (V033). */
    val refreshConfirmedAt: Instant? = null
)

/** The authenticated caller. The only source of "who" for every protected route. */
data class Actor(val accountId: UUID, val sessionId: UUID, val deviceId: String)

/** A session with its secrets, produced exactly once at issue or rotation and never stored. */
data class IssuedSession(val record: SessionRecord, val accessToken: String, val refreshToken: String)

sealed interface Authentication {
    data class Valid(val actor: Actor) : Authentication
    /** [reason] is a `WireReasons` value, or null when nothing should be said. */
    data class Invalid(val reason: String?) : Authentication
}

sealed interface RefreshOutcome {
    data class Rotated(val session: IssuedSession) : RefreshOutcome
    data class Denied(val reason: String?) : RefreshOutcome
    /** The token was replaced moments ago and its successor is in use: a stale caller. Nothing changed. */
    data object Superseded : RefreshOutcome
}

data class SessionView(val record: SessionRecord, val deviceName: String, val platform: String)

class SessionService(private val db: Db, private val auth: BackendConfig.Auth, private val clock: Clock) {

    /** Issues a session on the caller's transaction, after the account and device rows exist. */
    fun issue(tx: Tx, accountId: UUID, deviceId: String, method: String): IssuedSession {
        val now = clock.instant()
        val access = Tokens.opaque()
        val refresh = Tokens.opaque()
        val id = UUID.randomUUID()
        tx.execute(
            """INSERT INTO sessions (id, account_id, device_id, method, created_at, last_seen_at, access_token_hash, access_expires_at, refresh_token_hash, refresh_expires_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, accountId, deviceId, method, now, now, Tokens.hash(access), now.plus(auth.accessTokenTtl), Tokens.hash(refresh), now.plus(auth.refreshTokenTtl)
        )
        AuditLog.record(tx, accountId, AuditKind.SignedIn, now, deviceId, method, id)
        val record = SessionRecord(id, accountId, deviceId, method, now, now, now.plus(auth.accessTokenTtl), now.plus(auth.refreshTokenTtl), 0, null, null)
        return IssuedSession(record, access, refresh)
    }

    /** Resolves a bearer access token. Touches last-seen at most once a minute. */
    suspend fun authenticate(accessToken: String): Authentication {
        if (accessToken.length !in 16..256) return Authentication.Invalid(null)
        val hash = Tokens.hash(accessToken)
        val now = clock.instant()
        return db.transaction { tx ->
            val row = tx.queryOne(
                "SELECT s.*, a.state AS account_state FROM sessions s JOIN accounts a ON a.id = s.account_id WHERE s.access_token_hash = ?", hash
            ) { rs -> rs.toRecord() to AccountState.fromColumn(rs.getString("account_state")) } ?: return@transaction Authentication.Invalid(null)
            val (s, state) = row
            when {
                s.revokedAt != null -> Authentication.Invalid(WireReasons.SESSION_REVOKED)
                !s.accessExpiresAt.isAfter(now) -> Authentication.Invalid(WireReasons.SESSION_EXPIRED)
                state == AccountState.Locked -> Authentication.Invalid(WireReasons.ACCOUNT_LOCKED)
                state == AccountState.PendingDeletion -> Authentication.Invalid(WireReasons.ACCOUNT_PENDING_DELETION)
                else -> {
                    if (s.refreshConfirmedAt == null) {
                        // The pair from the latest rotation has reached its holder. Keyed on this access token so a
                        // request that read the row just before a concurrent rotation cannot confirm the next pair.
                        tx.execute("UPDATE sessions SET refresh_confirmed_at = ? WHERE id = ? AND access_token_hash = ? AND refresh_confirmed_at IS NULL", now, s.id, hash)
                    }
                    if (Duration.between(s.lastSeenAt, now) > TOUCH_INTERVAL) {
                        tx.execute("UPDATE sessions SET last_seen_at = ? WHERE id = ?", now, s.id)
                        DeviceRepository.touch(tx, s.accountId, s.deviceId, now)
                    }
                    Authentication.Valid(Actor(s.accountId, s.id, s.deviceId))
                }
            }
        }
    }

    suspend fun refresh(refreshToken: String, deviceId: String): RefreshOutcome {
        if (refreshToken.length !in 16..256) return RefreshOutcome.Denied(null)
        val hash = Tokens.hash(refreshToken)
        val now = clock.instant()
        return db.transaction { tx ->
            val current = tx.queryOne("SELECT * FROM sessions WHERE refresh_token_hash = ? FOR UPDATE", hash) { it.toRecord() }
            if (current != null) return@transaction rotate(tx, current, deviceId, now)

            // Not the current token. Was it the one the last rotation retired?
            val retired = tx.queryOne(
                "SELECT *, refresh_rotated_at FROM sessions WHERE previous_refresh_token_hash = ? FOR UPDATE", hash
            ) { rs -> rs.toRecord() to rs.instantOrNull("refresh_rotated_at") } ?: return@transaction RefreshOutcome.Denied(null)
            val (session, rotatedAt) = retired
            if (session.revokedAt != null) return@transaction RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
            if (session.deviceId == deviceId) {
                if (session.refreshConfirmedAt == null) {
                    // Nobody has used the pair the last rotation issued: its answer was lost on the way to this
                    // install, which is retrying with the only token it has. Rotate again from the same retired
                    // token, so a retry whose answer is lost too can itself be retried.
                    return@transaction rotate(tx, session, deviceId, now, retirePresented = false)
                }
                if (rotatedAt != null && Duration.between(rotatedAt, now) <= REUSE_LEEWAY) {
                    // The new pair is in use and this token was replaced moments ago: a caller that read it before
                    // the rotation. Handing it a pair would retire the one in use; revoking would sign the phone out.
                    return@transaction RefreshOutcome.Superseded
                }
            }
            // A copy of a retired token, presented after its successor was used, or from elsewhere: compromised.
            revokeInTx(tx, session, now, REASON_REFRESH_REUSE)
            AuditLog.record(tx, session.accountId, AuditKind.RefreshReuseDetected, now, session.deviceId, session.method, session.id)
            RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
        }
    }

    /**
     * Issues a new pair for [s]. [retirePresented] false is the lost-answer retry: the token that was presented
     * stays the retired one and the pair the lost answer carried is dropped, as nobody ever held it.
     */
    private fun rotate(tx: Tx, s: SessionRecord, deviceId: String, now: Instant, retirePresented: Boolean = true): RefreshOutcome {
        if (s.revokedAt != null) return RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
        if (!s.refreshExpiresAt.isAfter(now)) return RefreshOutcome.Denied(WireReasons.SESSION_EXPIRED)
        if (s.deviceId != deviceId) {
            // The token left the device it was issued to.
            revokeInTx(tx, s, now, REASON_DEVICE_MISMATCH)
            AuditLog.record(tx, s.accountId, AuditKind.RefreshReuseDetected, now, s.deviceId, s.method, s.id)
            return RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
        }
        val account = AccountRepository.get(tx, s.accountId) ?: return RefreshOutcome.Denied(null)
        when (account.state) {
            AccountState.Locked -> return RefreshOutcome.Denied(WireReasons.ACCOUNT_LOCKED)
            AccountState.PendingDeletion -> return RefreshOutcome.Denied(WireReasons.ACCOUNT_PENDING_DELETION)
            AccountState.Active -> Unit
        }
        val access = Tokens.opaque()
        val refresh = Tokens.opaque()
        val accessExpires = now.plus(auth.accessTokenTtl)
        val refreshExpires = now.plus(auth.refreshTokenTtl)
        val retired = if (retirePresented) "refresh_token_hash" else "previous_refresh_token_hash"
        tx.execute(
            """UPDATE sessions SET previous_refresh_token_hash = $retired, refresh_token_hash = ?, refresh_expires_at = ?,
               access_token_hash = ?, access_expires_at = ?, refresh_generation = refresh_generation + 1, refresh_rotated_at = ?,
               refresh_confirmed_at = NULL, last_seen_at = ?
               WHERE id = ?""",
            Tokens.hash(refresh), refreshExpires, Tokens.hash(access), accessExpires, now, now, s.id
        )
        DeviceRepository.touch(tx, s.accountId, s.deviceId, now)
        val record = s.copy(lastSeenAt = now, accessExpiresAt = accessExpires, refreshExpiresAt = refreshExpires, refreshGeneration = s.refreshGeneration + 1)
        return RefreshOutcome.Rotated(IssuedSession(record, access, refresh))
    }

    /** Revokes one of the account's sessions. False when it is not theirs or already gone. */
    suspend fun revoke(accountId: UUID, sessionId: UUID, byDeviceId: String, reason: String): Boolean = db.transaction { tx ->
        val s = tx.queryOne("SELECT * FROM sessions WHERE id = ? AND account_id = ? FOR UPDATE", sessionId, accountId) { it.toRecord() } ?: return@transaction false
        if (s.revokedAt != null) return@transaction false
        val now = clock.instant()
        revokeInTx(tx, s, now, reason)
        AuditLog.record(tx, accountId, if (s.deviceId == byDeviceId) AuditKind.SignedOut else AuditKind.SessionRevoked, now, byDeviceId, null, sessionId)
        true
    }

    /** Revokes every live session of the account except [keep]. */
    suspend fun revokeAll(accountId: UUID, keep: UUID?, byDeviceId: String?, reason: String): Int = db.transaction { tx ->
        revokeAllInTx(tx, accountId, keep, byDeviceId, reason)
    }

    fun revokeAllInTx(tx: Tx, accountId: UUID, keep: UUID?, byDeviceId: String?, reason: String): Int {
        val now = clock.instant()
        val n = if (keep == null) {
            tx.execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE account_id = ? AND revoked_at IS NULL", now, reason, accountId)
        } else {
            tx.execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE account_id = ? AND revoked_at IS NULL AND id <> ?", now, reason, accountId, keep)
        }
        if (n > 0) AuditLog.record(tx, accountId, AuditKind.SessionsRevokedAll, now, byDeviceId, null, keep)
        return n
    }

    suspend fun list(accountId: UUID): List<SessionView> = db.read { tx ->
        tx.query(
            """SELECT s.*, d.name AS device_name, d.platform AS device_platform FROM sessions s
               JOIN devices d ON d.account_id = s.account_id AND d.device_id = s.device_id
               WHERE s.account_id = ? AND s.revoked_at IS NULL AND s.refresh_expires_at > ?
               ORDER BY s.last_seen_at DESC""",
            accountId, clock.instant()
        ) { rs -> SessionView(rs.toRecord(), rs.getString("device_name"), rs.getString("device_platform")) }
    }

    private fun revokeInTx(tx: Tx, s: SessionRecord, now: Instant, reason: String) {
        tx.execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE id = ? AND revoked_at IS NULL", now, reason, s.id)
        // A revoked session must never be woken again: its push token goes in the same commit (docs/adr/0036).
        tx.execute("DELETE FROM push_tokens WHERE session_id = ?", s.id)
        // A device whose session ended no longer stands behind the point it published: the point goes with the
        // session, in the same commit, so no viewer is shown a position from a signed-out phone (docs/adr/0038 §50–51).
        tx.execute("DELETE FROM latest_locations WHERE account_id = ? AND device_id = ?", s.accountId, s.deviceId)
    }

    companion object {
        val TOUCH_INTERVAL: Duration = Duration.ofMinutes(1)
        val REUSE_LEEWAY: Duration = Duration.ofSeconds(60)
        const val REASON_SIGN_OUT = "sign_out"
        const val REASON_REVOKED_BY_OWNER = "revoked_by_owner"
        const val REASON_REVOKE_ALL = "revoke_all"
        const val REASON_REFRESH_REUSE = "refresh_reuse"
        const val REASON_DEVICE_MISMATCH = "device_mismatch"
        const val REASON_DELETION = "account_deletion"
        const val REASON_LOCKED = "account_locked"

        fun ResultSet.toRecord() = SessionRecord(
            id = getObject("id", UUID::class.java),
            accountId = getObject("account_id", UUID::class.java),
            deviceId = getString("device_id"),
            method = getString("method"),
            createdAt = instant("created_at"),
            lastSeenAt = instant("last_seen_at"),
            accessExpiresAt = instant("access_expires_at"),
            refreshExpiresAt = instant("refresh_expires_at"),
            refreshGeneration = getInt("refresh_generation"),
            revokedAt = instantOrNull("revoked_at"),
            revokedReason = getString("revoked_reason"),
            refreshConfirmedAt = instantOrNull("refresh_confirmed_at")
        )
    }
}
