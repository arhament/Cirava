package com.cirava.backend.auth

import com.cirava.backend.accounts.Account
import com.cirava.backend.accounts.AccountRepository
import com.cirava.backend.accounts.AccountState
import com.cirava.backend.accounts.AuditKind
import com.cirava.backend.accounts.AuditLog
import com.cirava.backend.accounts.DeviceRepository
import com.cirava.backend.accounts.EmailAddress
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.infrastructure.Tokens
import com.cirava.backend.notifications.EmailMessage
import com.cirava.backend.notifications.EmailSendResult
import com.cirava.backend.notifications.EmailTemplates
import com.cirava.backend.notifications.TransactionalEmailProvider
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.backend.sessions.IssuedSession
import com.cirava.backend.sessions.SessionService
import com.cirava.contract.v1.DeviceDescriptor
import com.cirava.contract.v1.WireReasons
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Email-code sign-in and account bootstrap (docs/adr/0033, ADR 0004). One flow for a
 * new and a returning person: the code proves control of the address; if no account
 * has that address, one is created in the same transaction that issues the session.
 *
 * Codes are six digits, live ten minutes, allow five attempts and are consumed on
 * success. They are stored as an HMAC under the server pepper, so a copied table is
 * worthless without the process's environment. The start response is identical for a
 * known and an unknown address.
 */
class EmailCodeService(
    private val db: Db,
    private val auth: BackendConfig.Auth,
    private val sessions: SessionService,
    private val email: TransactionalEmailProvider,
    private val outbox: OutboxWriter,
    private val clock: Clock
) {
    private val log = LoggerFactory.getLogger(EmailCodeService::class.java)

    data class Started(val challengeId: UUID, val expiresAt: Instant, val codeLength: Int)

    sealed interface Verification {
        data class SignedIn(val session: IssuedSession, val account: Account, val created: Boolean) : Verification
        /** [reason] is a `WireReasons` value. */
        data class Rejected(val reason: String) : Verification
        data class Refused(val reason: String) : Verification
    }

    sealed interface StartOutcome {
        data class Ok(val started: Started) : StartOutcome
        data object InvalidAddress : StartOutcome
        data object InvalidDevice : StartOutcome
        data object DeliveryFailed : StartOutcome
    }

    suspend fun start(rawEmail: String, device: DeviceDescriptor): StartOutcome {
        val address = EmailAddress.normalise(rawEmail) ?: return StartOutcome.InvalidAddress
        if (!DeviceRepository.isValidId(device.deviceId)) return StartOutcome.InvalidDevice
        val now = clock.instant()
        val code = Tokens.numericCode(CODE_LENGTH)
        val id = UUID.randomUUID()
        val expiresAt = now.plus(auth.emailCodeTtl)
        db.transaction { tx ->
            // Any earlier open challenge for the address is closed: one live code per address.
            tx.execute("UPDATE email_challenges SET consumed_at = ? WHERE email = ? AND consumed_at IS NULL", now, address)
            tx.execute(
                "INSERT INTO email_challenges (id, email, code_hash, device_id, created_at, expires_at, attempts, max_attempts) VALUES (?, ?, ?, ?, ?, ?, 0, ?)",
                id, address, codeHash(id, code), device.deviceId, now, expiresAt, auth.emailCodeMaxAttempts
            )
        }
        val (subject, text) = EmailTemplates.signInCode(code, auth.emailCodeTtl.toMinutes())
        return when (val sent = email.send(EmailMessage(address, subject, text, now))) {
            EmailSendResult.Sent -> StartOutcome.Ok(Started(id, expiresAt, CODE_LENGTH))
            is EmailSendResult.Failed -> {
                log.warn("email.send_failed provider={} reason={}", email.name, sent.reason)
                db.transaction { tx -> tx.execute("UPDATE email_challenges SET consumed_at = ? WHERE id = ?", now, id) }
                StartOutcome.DeliveryFailed
            }
        }
    }

    suspend fun verify(challengeId: UUID, code: String, device: DeviceDescriptor, devicePublicKey: String? = null): Verification {
        if (!DeviceRepository.isValidId(device.deviceId)) return Verification.Rejected(WireReasons.CODE_INVALID)
        val now = clock.instant()
        return db.transaction { tx ->
            val row = tx.queryOne("SELECT * FROM email_challenges WHERE id = ? FOR UPDATE", challengeId) { rs ->
                Challenge(rs.getString("email"), rs.getString("code_hash"), rs.getString("device_id"), rs.instant("expires_at"), rs.getInt("attempts"), rs.getInt("max_attempts"), rs.instantOrNull("consumed_at"))
            } ?: return@transaction Verification.Rejected(WireReasons.CODE_INVALID)

            if (row.consumedAt != null) return@transaction Verification.Rejected(WireReasons.CODE_EXPIRED)
            if (!row.expiresAt.isAfter(now)) {
                tx.execute("UPDATE email_challenges SET consumed_at = ? WHERE id = ?", now, challengeId)
                return@transaction Verification.Rejected(WireReasons.CODE_EXPIRED)
            }
            if (row.attempts >= row.maxAttempts) return@transaction Verification.Rejected(WireReasons.CHALLENGE_EXHAUSTED)
            // The code is bound to the device that asked for it: a code read over someone's shoulder cannot be used elsewhere.
            val matches = row.deviceId == device.deviceId && code.length == CODE_LENGTH && Tokens.constantTimeEquals(codeHash(challengeId, code), row.codeHash)
            if (!matches) {
                val attempts = row.attempts + 1
                tx.execute("UPDATE email_challenges SET attempts = ?, consumed_at = CASE WHEN ? >= max_attempts THEN ? ELSE NULL END WHERE id = ?", attempts, attempts, now, challengeId)
                return@transaction Verification.Rejected(if (attempts >= row.maxAttempts) WireReasons.CHALLENGE_EXHAUSTED else WireReasons.CODE_INVALID)
            }
            tx.execute("UPDATE email_challenges SET consumed_at = ?, attempts = attempts + 1 WHERE id = ?", now, challengeId)

            var created = false
            val account = AccountRepository.findByEmail(tx, row.email) ?: run {
                created = true
                AccountRepository.create(tx, row.email, now).also { a ->
                    AuditLog.record(tx, a.id, AuditKind.AccountCreated, now, device.deviceId, METHOD)
                    outbox.append(tx, "Account", a.id.toString(), "AccountCreated", """{"accountId":"${a.id}"}""")
                }
            }
            when (account.state) {
                AccountState.Locked -> return@transaction Verification.Refused(WireReasons.ACCOUNT_LOCKED)
                AccountState.PendingDeletion -> {
                    // Proving the email again inside the grace period is the person changing their mind.
                    AccountRepository.cancelDeletion(tx, account.id, now)
                    AuditLog.record(tx, account.id, AuditKind.DeletionCancelled, now, device.deviceId, METHOD)
                }
                AccountState.Active -> Unit
            }
            DeviceRepository.upsert(tx, account.id, device.deviceId, device.name, device.platform, device.appVersion, now)
            Verification.SignedIn(sessions.issue(tx, account.id, device.deviceId, METHOD, devicePublicKey), account, created)
        }
    }

    /** Housekeeping: challenges are useless after expiry and are not kept. */
    suspend fun purgeExpired(): Int = db.transaction { tx ->
        tx.execute("DELETE FROM email_challenges WHERE expires_at < ?", clock.instant().minusSeconds(3600))
    }

    private fun codeHash(challengeId: UUID, code: String) = Tokens.hmacHex(auth.pepper, challengeId.toString(), code)

    private class Challenge(val email: String, val codeHash: String, val deviceId: String, val expiresAt: Instant, val attempts: Int, val maxAttempts: Int, val consumedAt: Instant?)

    companion object {
        const val CODE_LENGTH = 6
        const val METHOD = "EmailCode"
    }
}
