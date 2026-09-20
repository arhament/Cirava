package com.cirava.backend.push

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.contract.v1.PushPlatforms
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** One registered push address: which session, which account, which platform. The token itself is never logged. */
data class PushToken(val sessionId: UUID, val accountId: UUID, val platform: String, val token: String, val registeredAt: Instant, val updatedAt: Instant)

/**
 * Push tokens (docs/adr/0036): one per signed-in session, unique per token. A token that
 * moves to a new session (reinstall, new sign-in on the same phone) leaves its old row;
 * a session's revocation deletes its row in the same commit; the platform's
 * "unregistered" answer deletes it too.
 */
class PushTokenStore(private val db: Db, private val clock: Clock) {

    sealed interface Registration {
        data object Registered : Registration
        data class Invalid(val reason: String) : Registration
    }

    suspend fun register(accountId: UUID, sessionId: UUID, platform: String, token: String): Registration {
        if (platform != PushPlatforms.FCM) return Registration.Invalid("platform must be ${PushPlatforms.FCM}")
        if (token.isBlank() || token.length > MAX_TOKEN_LENGTH || token.any { it.isWhitespace() || it.isISOControl() }) return Registration.Invalid("token is not valid")
        val now = clock.instant()
        db.transaction { tx ->
            tx.execute("DELETE FROM push_tokens WHERE token = ? AND session_id <> ?", token, sessionId)
            tx.execute(
                """INSERT INTO push_tokens (session_id, account_id, platform, token, registered_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT (session_id) DO UPDATE SET platform = EXCLUDED.platform, token = EXCLUDED.token, updated_at = EXCLUDED.updated_at""",
                sessionId, accountId, platform, token, now, now
            )
        }
        return Registration.Registered
    }

    suspend fun unregister(sessionId: UUID): Boolean = db.transaction { tx -> tx.execute("DELETE FROM push_tokens WHERE session_id = ?", sessionId) > 0 }

    /** The platform said this address is dead: forget it wherever it is. */
    fun deleteToken(tx: Tx, token: String): Int = tx.execute("DELETE FROM push_tokens WHERE token = ?", token)

    /** Live addresses for these accounts: only sessions that are neither revoked nor past their refresh life. */
    fun tokensFor(tx: Tx, accountIds: Collection<UUID>, now: Instant): List<PushToken> {
        if (accountIds.isEmpty()) return emptyList()
        val placeholders = accountIds.joinToString(",") { "?" }
        return tx.query(
            """SELECT p.session_id, p.account_id, p.platform, p.token, p.registered_at, p.updated_at
               FROM push_tokens p JOIN sessions s ON s.id = p.session_id
               WHERE p.account_id IN ($placeholders) AND s.revoked_at IS NULL AND s.refresh_expires_at > ?
               ORDER BY p.account_id, p.registered_at""",
            *accountIds.toTypedArray(), now
        ) { rs ->
            PushToken(rs.getObject("session_id", UUID::class.java), rs.getObject("account_id", UUID::class.java), rs.getString("platform"), rs.getString("token"), rs.instant("registered_at"), rs.instant("updated_at"))
        }
    }

    suspend fun forSession(sessionId: UUID): PushToken? = db.read { tx ->
        tx.queryOne("SELECT * FROM push_tokens WHERE session_id = ?", sessionId) { rs ->
            PushToken(rs.getObject("session_id", UUID::class.java), rs.getObject("account_id", UUID::class.java), rs.getString("platform"), rs.getString("token"), rs.instant("registered_at"), rs.instant("updated_at"))
        }
    }

    companion object {
        const val MAX_TOKEN_LENGTH = 4096
    }
}
