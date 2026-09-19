package com.cirava.backend.accounts

import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.persistence.Db
import com.cirava.backend.sessions.SessionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Account lifecycle beyond sign-in (docs/adr/0033): the person's own view of their
 * account, deletion with a grace period, and the housekeeping that removes what the
 * product promised to remove. Every operation is keyed by the account the session
 * resolved to; no route takes an account id from a client.
 */
class AccountService(
    private val db: Db,
    private val auth: BackendConfig.Auth,
    private val sessions: SessionService,
    private val outbox: OutboxWriter,
    private val clock: Clock
) {
    private val log = LoggerFactory.getLogger(AccountService::class.java)

    suspend fun get(accountId: UUID): Account? = db.read { tx -> AccountRepository.get(tx, accountId) }

    suspend fun audit(accountId: UUID): List<AuditEvent> = db.read { tx -> AuditLog.recent(tx, accountId) }

    suspend fun deviceNames(accountId: UUID): Map<String, String> = db.read { tx ->
        tx.query("SELECT device_id, name FROM devices WHERE account_id = ?", accountId) { rs -> rs.getString("device_id") to rs.getString("name") }.toMap()
    }

    /**
     * Schedules deletion after the grace period and signs the person out everywhere
     * now: the account cannot be used while it waits, and signing in again with the
     * verified email within the period cancels the deletion (the person changed their
     * mind — nothing was lost yet).
     */
    suspend fun requestDeletion(accountId: UUID, deviceId: String): Instant = db.transaction { tx ->
        val account = AccountRepository.lockForUpdate(tx, accountId) ?: throw IllegalStateException("account vanished")
        val now = clock.instant()
        account.deletionScheduledFor?.takeIf { account.state == AccountState.PendingDeletion }?.let { return@transaction it }
        val scheduledFor = now.plus(auth.deletionGrace)
        AccountRepository.scheduleDeletion(tx, accountId, now, scheduledFor)
        sessions.revokeAllInTx(tx, accountId, null, deviceId, SessionService.REASON_DELETION)
        AuditLog.record(tx, accountId, AuditKind.DeletionRequested, now, deviceId)
        outbox.append(tx, "Account", accountId.toString(), "AccountDeletionScheduled", """{"accountId":"$accountId"}""")
        scheduledFor
    }

    /** Called when a verified email code arrives for a pending-deletion account: the person is back. */
    suspend fun cancelDeletion(accountId: UUID, deviceId: String): Boolean = db.transaction { tx ->
        val account = AccountRepository.lockForUpdate(tx, accountId) ?: return@transaction false
        if (account.state != AccountState.PendingDeletion) return@transaction false
        val now = clock.instant()
        AccountRepository.cancelDeletion(tx, accountId, now)
        AuditLog.record(tx, accountId, AuditKind.DeletionCancelled, now, deviceId)
        true
    }

    /** Removes accounts whose grace period has passed. Cascades take everything that was theirs. */
    suspend fun purgeDueDeletions(limit: Int = 100): Int = db.transaction { tx ->
        val now = clock.instant()
        val due = AccountRepository.dueForDeletion(tx, now, limit)
        for (id in due) {
            outbox.append(tx, "Account", id.toString(), "AccountDeleted", """{"accountId":"$id"}""")
            AccountRepository.delete(tx, id)
            log.info("account.deleted id={}", id)
        }
        due.size
    }

    /** Periodic housekeeping: deletions due, challenges long expired, idempotency keys past retention. */
    fun startMaintenance(scope: CoroutineScope, interval: Duration, extra: suspend () -> Unit): Job = scope.launch {
        while (isActive) {
            try {
                purgeDueDeletions()
                extra()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.error("maintenance.pass_failed reason={}", t.toString())
            }
            delay(interval.toMillis())
        }
    }
}
