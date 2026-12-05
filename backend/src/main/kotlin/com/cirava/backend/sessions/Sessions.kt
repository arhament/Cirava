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
 *
 * Hardened after the final audit (docs/security/refresh-token-fix-final-audit.md):
 *  - M1: a session made with a device key needs every refresh signed by it ([DeviceKeys]).
 *  - M2: a lost-answer retry is refused past the retired token's own expiry, never extends it,
 *    and is capped at [MAX_REPLAYS] in a row; each one is logged.
 *  - M3: every token the holder rotated away is remembered ([retired_refresh_tokens]) for the
 *    refresh lifetime; one presented again revokes, however old.
 *  - L1: a refused stale caller (409) is recorded in the person's security history.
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
    val refreshConfirmedAt: Instant? = null,
    val refreshRotatedAt: Instant? = null,
    /** The retired token's own expiry (V034); null for tokens retired before it existed. */
    val previousRefreshExpiresAt: Instant? = null,
    /** Lost-answer retries since the last confirmed or ordinary rotation (V034). */
    val refreshReplays: Int = 0,
    /** The device key every refresh must be signed with, or null for a session made without one (V034). */
    val devicePublicKey: String? = null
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

    /**
     * Issues a session on the caller's transaction, after the account and device rows exist. [devicePublicKey] binds
     * it to the install's key (M1); the route has already refused one that does not parse, and null leaves the
     * session unbound, as for an app that predates device keys.
     */
    fun issue(tx: Tx, accountId: UUID, deviceId: String, method: String, devicePublicKey: String? = null): IssuedSession {
        val now = clock.instant()
        val access = Tokens.opaque()
        val refresh = Tokens.opaque()
        val id = UUID.randomUUID()
        val key = devicePublicKey?.takeIf { DeviceKeys.parse(it) != null }
        tx.execute(
            """INSERT INTO sessions (id, account_id, device_id, method, created_at, last_seen_at, access_token_hash, access_expires_at, refresh_token_hash, refresh_expires_at, device_public_key)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, accountId, deviceId, method, now, now, Tokens.hash(access), now.plus(auth.accessTokenTtl), Tokens.hash(refresh), now.plus(auth.refreshTokenTtl), key
        )
        AuditLog.record(tx, accountId, AuditKind.SignedIn, now, deviceId, method, id)
        val record = SessionRecord(id, accountId, deviceId, method, now, now, now.plus(auth.accessTokenTtl), now.plus(auth.refreshTokenTtl), 0, null, null, devicePublicKey = key)
        return IssuedSession(record, access, refresh)
    }

    /**
     * Whether a session is still one to serve: not revoked, not expired, its account usable. For a long-lived
     * connection that authenticated once — its access token is rotated away every few minutes by the app's own
     * refreshes, which must not end the connection (audit I5); revocation still does.
     */
    suspend fun isLive(sessionId: UUID): Boolean = db.read { tx ->
        tx.queryOne(
            "SELECT s.revoked_at, s.refresh_expires_at, a.state FROM sessions s JOIN accounts a ON a.id = s.account_id WHERE s.id = ?", sessionId
        ) { rs -> rs.instantOrNull("revoked_at") == null && rs.instant("refresh_expires_at").isAfter(clock.instant()) && AccountState.fromColumn(rs.getString("state")) == AccountState.Active } ?: false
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

    /**
     * Exchanges a refresh token for a new pair. [deviceId] is what the client claims to be; [proof] is its signature
     * over [DeviceKeys.refreshMessage], required when the session was made with a device key.
     *
     * [offeredKey] is the device key an updated app sends with every refresh. A session made before the app had keys
     * is bound to it on its first refresh that carries the key and a valid signature by it, so existing installs do
     * not stay unbound until their next sign-in. Whoever refreshes first binds it; if that was a copy, the real
     * install's next refresh cannot sign for the copy's key and the session is revoked — the same signal the
     * unbound session gives today, no weaker. A key offered for a session already bound is ignored.
     */
    suspend fun refresh(refreshToken: String, deviceId: String, proof: String? = null, offeredKey: String? = null): RefreshOutcome {
        if (refreshToken.length !in 16..256) return RefreshOutcome.Denied(null)
        val hash = Tokens.hash(refreshToken)
        val now = clock.instant()
        val message = DeviceKeys.refreshMessage(deviceId, refreshToken)
        val bind = offeredKey?.takeIf { DeviceKeys.verify(it, message, proof) }
        return db.transaction { tx ->
            val current = tx.queryOne("SELECT * FROM sessions WHERE refresh_token_hash = ? FOR UPDATE", hash) { it.toRecord() }
            if (current != null) {
                if (current.revokedAt != null) return@transaction RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
                if (current.deviceId != deviceId) return@transaction compromised(tx, current, now, REASON_DEVICE_MISMATCH)
                if (!proven(current, message, proof)) return@transaction compromised(tx, current, now, REASON_KEY_MISMATCH)
                return@transaction rotate(tx, current, now, retirePresented = true, bind = bind)
            }

            // Not the current token. Was it the one the last rotation retired?
            val session = tx.queryOne("SELECT * FROM sessions WHERE previous_refresh_token_hash = ? FOR UPDATE", hash) { it.toRecord() }
                ?: return@transaction olderGeneration(tx, hash, now)
            if (session.revokedAt != null) return@transaction RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
            // From another device, or without the device's key: a copy, whatever state the pair is in.
            if (session.deviceId != deviceId) return@transaction compromised(tx, session, now, REASON_REFRESH_REUSE)
            if (!proven(session, message, proof)) return@transaction compromised(tx, session, now, REASON_KEY_MISMATCH)
            if (session.refreshConfirmedAt == null) {
                // Nobody has used the pair the last rotation issued: its answer was lost on the way to this install,
                // which is retrying with the only token it has. Rotate again from the same retired token, so a retry
                // whose answer is lost too can itself be retried — within the retired token's own lifetime, and only
                // so many times in a row.
                val retiredExpiry = session.previousRefreshExpiresAt ?: (session.refreshRotatedAt ?: session.createdAt).plus(auth.refreshTokenTtl)
                if (!retiredExpiry.isAfter(now)) return@transaction RefreshOutcome.Denied(WireReasons.SESSION_EXPIRED)
                if (session.refreshReplays >= MAX_REPLAYS) return@transaction compromised(tx, session, now, REASON_REPLAY_LIMIT)
                log.info("session.refresh_retried session={} replays={}", session.id, session.refreshReplays + 1)
                return@transaction rotate(tx, session, now, retirePresented = false, bind = bind)
            }
            val rotatedAt = session.refreshRotatedAt
            if (rotatedAt != null && Duration.between(rotatedAt, now) <= REUSE_LEEWAY) {
                // The new pair is in use and this token was replaced moments ago: a caller that read it before the
                // rotation, or a copy tried quickly. No pair, no revocation — but it goes in the person's history.
                AuditLog.record(tx, session.accountId, AuditKind.RefreshRefused, now, session.deviceId, session.method, session.id)
                log.info("session.refresh_superseded session={}", session.id)
                return@transaction RefreshOutcome.Superseded
            }
            // A copy of a retired token, presented after its successor was used: compromised.
            compromised(tx, session, now, REASON_REFRESH_REUSE)
        }
    }

    /** A signature is needed only from a session made with a device key. */
    private fun proven(s: SessionRecord, message: ByteArray, proof: String?): Boolean =
        s.devicePublicKey == null || DeviceKeys.verify(s.devicePublicKey, message, proof)

    /** A token that is neither current nor the last retired: one the holder rotated away longer ago (M3), or unknown. */
    private fun olderGeneration(tx: Tx, hash: String, now: Instant): RefreshOutcome {
        val session = tx.queryOne(
            "SELECT s.* FROM retired_refresh_tokens r JOIN sessions s ON s.id = r.session_id WHERE r.token_hash = ? FOR UPDATE OF s", hash
        ) { it.toRecord() } ?: return RefreshOutcome.Denied(null)
        if (session.revokedAt != null) return RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
        return compromised(tx, session, now, REASON_REFRESH_REUSE)
    }

    /** The session is in someone else's hands too: end it, say so in the person's history, and tell the caller. */
    private fun compromised(tx: Tx, s: SessionRecord, now: Instant, reason: String): RefreshOutcome {
        revokeInTx(tx, s, now, reason)
        AuditLog.record(tx, s.accountId, AuditKind.RefreshReuseDetected, now, s.deviceId, s.method, s.id)
        log.warn("session.refresh_compromised session={} reason={}", s.id, reason)
        return RefreshOutcome.Denied(WireReasons.SESSION_REVOKED)
    }

    /**
     * Issues a new pair for [s], whose device and key the caller has checked.
     *  - [retirePresented] true, an ordinary rotation: the current token becomes the retired one, with its own expiry;
     *    the token retired before it goes to [retired_refresh_tokens]; the retry count starts again.
     *  - false, a lost-answer retry: the retired token and its expiry stay as they are, the pair the lost answer
     *    carried is dropped (nobody ever held it), and the retry is counted.
     * [bind] is a verified device key for a session that has none yet; it is never written over an existing one.
     */
    private fun rotate(tx: Tx, s: SessionRecord, now: Instant, retirePresented: Boolean, bind: String? = null): RefreshOutcome {
        if (!s.refreshExpiresAt.isAfter(now)) return RefreshOutcome.Denied(WireReasons.SESSION_EXPIRED)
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
        if (retirePresented) {
            tx.execute(
                """INSERT INTO retired_refresh_tokens (token_hash, session_id, retired_at)
                   SELECT previous_refresh_token_hash, id, ? FROM sessions WHERE id = ? AND previous_refresh_token_hash IS NOT NULL
                   ON CONFLICT (token_hash) DO NOTHING""",
                now, s.id
            )
            tx.execute("DELETE FROM retired_refresh_tokens WHERE session_id = ? AND retired_at < ?", s.id, now.minus(auth.refreshTokenTtl))
            tx.execute(
                """UPDATE sessions SET previous_refresh_token_hash = refresh_token_hash, previous_refresh_expires_at = refresh_expires_at,
                   refresh_token_hash = ?, refresh_expires_at = ?, access_token_hash = ?, access_expires_at = ?,
                   refresh_generation = refresh_generation + 1, refresh_rotated_at = ?, refresh_confirmed_at = NULL, refresh_replays = 0, last_seen_at = ?
                   WHERE id = ?""",
                Tokens.hash(refresh), refreshExpires, Tokens.hash(access), accessExpires, now, now, s.id
            )
        } else {
            tx.execute(
                """UPDATE sessions SET refresh_token_hash = ?, refresh_expires_at = ?, access_token_hash = ?, access_expires_at = ?,
                   refresh_generation = refresh_generation + 1, refresh_rotated_at = ?, refresh_confirmed_at = NULL, refresh_replays = refresh_replays + 1, last_seen_at = ?
                   WHERE id = ?""",
                Tokens.hash(refresh), refreshExpires, Tokens.hash(access), accessExpires, now, now, s.id
            )
        }
        val boundKey = if (s.devicePublicKey == null && bind != null) {
            tx.execute("UPDATE sessions SET device_public_key = ? WHERE id = ? AND device_public_key IS NULL", bind, s.id)
            log.info("session.device_key_bound session={}", s.id)
            bind
        } else s.devicePublicKey
        DeviceRepository.touch(tx, s.accountId, s.deviceId, now)
        val record = s.copy(lastSeenAt = now, accessExpiresAt = accessExpires, refreshExpiresAt = refreshExpires, refreshGeneration = s.refreshGeneration + 1, devicePublicKey = boundKey)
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
        /** A refresh of a key-bound session without a valid signature by its device key (M1). */
        const val REASON_KEY_MISMATCH = "key_mismatch"
        /** More lost-answer retries in a row than any phone produces (M2). */
        const val REASON_REPLAY_LIMIT = "refresh_replay_limit"
        /** Lost-answer retries allowed in a row before the session is treated as copied. */
        const val MAX_REPLAYS = 20
        private val log = org.slf4j.LoggerFactory.getLogger(SessionService::class.java)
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
            refreshConfirmedAt = instantOrNull("refresh_confirmed_at"),
            refreshRotatedAt = instantOrNull("refresh_rotated_at"),
            previousRefreshExpiresAt = instantOrNull("previous_refresh_expires_at"),
            refreshReplays = getInt("refresh_replays"),
            devicePublicKey = getString("device_public_key")
        )
    }
}
