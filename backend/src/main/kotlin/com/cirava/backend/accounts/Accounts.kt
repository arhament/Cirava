package com.cirava.backend.accounts

import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * The account as the server knows it (docs/adr/0033): an opaque id, one verified
 * email, a state. Nothing about the person beyond that is stored in this table, and
 * nothing here is ever read from a client claim — the account behind a request is
 * always the one the session resolves to.
 */
enum class AccountState(val column: String) {
    Active("active"), Locked("locked"), PendingDeletion("pending_deletion");

    companion object { fun fromColumn(v: String) = entries.first { it.column == v } }
}

data class Account(
    val id: UUID,
    val email: String,
    val emailVerifiedAt: Instant,
    val state: AccountState,
    val createdAt: Instant,
    val lockedReason: String?,
    val deletionRequestedAt: Instant?,
    val deletionScheduledFor: Instant?
)

/** A device the person can recognise; keyed by the app-generated id, scoped to the account. */
data class Device(
    val accountId: UUID,
    val deviceId: String,
    val name: String,
    val platform: String,
    val appVersion: String,
    val firstSeenAt: Instant,
    val lastSeenAt: Instant
)

/** Trimmed, lower-cased, structurally plausible. The only normalisation the server applies. */
object EmailAddress {
    private val shape = Regex("^[^@\\s]{1,64}@[^@\\s]{1,189}\\.[^@\\s.]{2,63}$")
    fun normalise(raw: String): String? {
        val e = raw.trim().lowercase()
        return e.takeIf { it.length in 3..254 && shape.matches(it) }
    }
}

object AccountRepository {

    fun findByEmail(tx: Tx, email: String): Account? =
        tx.queryOne("SELECT * FROM accounts WHERE email = ?", email) { it.toAccount() }

    fun get(tx: Tx, id: UUID): Account? =
        tx.queryOne("SELECT * FROM accounts WHERE id = ?", id) { it.toAccount() }

    /** Locks the row for the rest of the transaction; state changes go through this. */
    fun lockForUpdate(tx: Tx, id: UUID): Account? =
        tx.queryOne("SELECT * FROM accounts WHERE id = ? FOR UPDATE", id) { it.toAccount() }

    fun create(tx: Tx, email: String, now: Instant): Account {
        val id = UUID.randomUUID()
        tx.execute(
            "INSERT INTO accounts (id, email, email_verified_at, state, created_at, updated_at) VALUES (?, ?, ?, 'active', ?, ?)",
            id, email, now, now, now
        )
        return Account(id, email, now, AccountState.Active, now, null, null, null)
    }

    fun scheduleDeletion(tx: Tx, id: UUID, now: Instant, scheduledFor: Instant) {
        tx.execute(
            "UPDATE accounts SET state = 'pending_deletion', deletion_requested_at = ?, deletion_scheduled_for = ?, updated_at = ? WHERE id = ?",
            now, scheduledFor, now, id
        )
    }

    fun cancelDeletion(tx: Tx, id: UUID, now: Instant) {
        tx.execute(
            "UPDATE accounts SET state = 'active', deletion_requested_at = NULL, deletion_scheduled_for = NULL, updated_at = ? WHERE id = ? AND state = 'pending_deletion'",
            now, id
        )
    }

    fun lock(tx: Tx, id: UUID, now: Instant, reason: String) {
        tx.execute("UPDATE accounts SET state = 'locked', locked_at = ?, locked_reason = ?, updated_at = ? WHERE id = ?", now, reason, now, id)
    }

    fun dueForDeletion(tx: Tx, now: Instant, limit: Int): List<UUID> =
        tx.query("SELECT id FROM accounts WHERE state = 'pending_deletion' AND deletion_scheduled_for <= ? ORDER BY deletion_scheduled_for LIMIT ?", now, limit) {
            it.getObject("id", UUID::class.java)
        }

    /** Everything about the account goes with it (cascades): devices, sessions, passkeys, audit. */
    fun delete(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM accounts WHERE id = ?", id)

    private fun ResultSet.toAccount() = Account(
        id = getObject("id", UUID::class.java),
        email = getString("email"),
        emailVerifiedAt = instant("email_verified_at"),
        state = AccountState.fromColumn(getString("state")),
        createdAt = instant("created_at"),
        lockedReason = getString("locked_reason"),
        deletionRequestedAt = instantOrNull("deletion_requested_at"),
        deletionScheduledFor = instantOrNull("deletion_scheduled_for")
    )
}

object DeviceRepository {
    private val idShape = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun isValidId(deviceId: String) = idShape.matches(deviceId)

    /** Creates the device on first sight, refreshes its description and last-seen on every later one. */
    fun upsert(tx: Tx, accountId: UUID, deviceId: String, name: String, platform: String, appVersion: String, now: Instant): Device {
        require(isValidId(deviceId))
        tx.execute(
            """INSERT INTO devices (account_id, device_id, name, platform, app_version, first_seen_at, last_seen_at)
               VALUES (?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (account_id, device_id) DO UPDATE SET name = EXCLUDED.name, platform = EXCLUDED.platform, app_version = EXCLUDED.app_version, last_seen_at = EXCLUDED.last_seen_at""",
            accountId, deviceId, name.take(64), platform.take(16), appVersion.take(32), now, now
        )
        return get(tx, accountId, deviceId)!!
    }

    fun get(tx: Tx, accountId: UUID, deviceId: String): Device? =
        tx.queryOne("SELECT * FROM devices WHERE account_id = ? AND device_id = ?", accountId, deviceId) { rs ->
            Device(accountId, rs.getString("device_id"), rs.getString("name"), rs.getString("platform"), rs.getString("app_version"), rs.instant("first_seen_at"), rs.instant("last_seen_at"))
        }

    fun touch(tx: Tx, accountId: UUID, deviceId: String, now: Instant) {
        tx.execute("UPDATE devices SET last_seen_at = ? WHERE account_id = ? AND device_id = ?", now, accountId, deviceId)
    }
}
