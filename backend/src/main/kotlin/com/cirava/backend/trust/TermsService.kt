package com.cirava.backend.trust

import com.cirava.backend.accounts.AuditKind
import com.cirava.backend.accounts.AuditLog
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.contract.v1.TermsInfoResponse
import com.cirava.contract.v1.TermsStatusResponse
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Terms of use (docs/legal/terms-of-use.md, approved 29 Nov 2026).
 *
 * The current version is the latest **material** row of `terms_versions` (section 16: only a change that matters asks
 * people again). Accepting records the version and the time; nothing about the phone. [enforced] decides whether
 * new content is refused without it. It is off by default, so turning it on is a deliberate step (the owner's) once
 * an app that can show the terms has reached people; with it off, everything works and the app still asks.
 *
 * Never consulted for reading, safety, location, reports, blocks, export, deletion, sign-in or calls.
 */
class TermsService(private val db: Db, private val clock: Clock, val enforced: Boolean, private val url: String = URL) {
    private val log = LoggerFactory.getLogger("cirava.terms")

    sealed interface Outcome {
        data class Accepted(val status: TermsStatusResponse) : Outcome
        /** Not the current version: the app is older (or newer) than the terms this server holds. */
        data class NotCurrent(val current: String) : Outcome
    }

    private data class Version(val version: String, val publishedAt: Instant)

    private fun current(tx: Tx): Version =
        tx.queryOne("SELECT version, published_at FROM terms_versions WHERE material ORDER BY published_at DESC, version DESC LIMIT 1") {
            Version(it.getString("version"), it.instant("published_at"))
        } ?: error("terms_versions has no material version")

    suspend fun info(): TermsInfoResponse = db.read { tx ->
        val v = current(tx)
        TermsInfoResponse(v.version, v.publishedAt.toString(), url)
    }

    suspend fun status(account: UUID): TermsStatusResponse = db.read { tx -> statusIn(tx, account) }

    private fun statusIn(tx: Tx, account: UUID): TermsStatusResponse {
        val v = current(tx)
        val latest = tx.queryOne(
            "SELECT version, accepted_at FROM terms_acceptances WHERE account_id = ? ORDER BY accepted_at DESC, version DESC LIMIT 1", account
        ) { it.getString("version") to it.instant("accepted_at") }
        val upToDate = acceptedIn(tx, account, v.version)
        return TermsStatusResponse(
            currentVersion = v.version,
            acceptedVersion = latest?.first,
            acceptedAt = latest?.second?.toString(),
            upToDate = upToDate,
            required = enforced && !upToDate,
            url = url
        )
    }

    private fun acceptedIn(tx: Tx, account: UUID, version: String): Boolean =
        tx.queryOne("SELECT 1 FROM terms_acceptances WHERE account_id = ? AND version = ?", account, version) { true } ?: false

    /** Accepting the current version again is a no-op that answers the same status (the first time is kept). */
    suspend fun accept(account: UUID, version: String): Outcome {
        val outcome = db.transaction { tx ->
            val v = current(tx)
            if (version != v.version) return@transaction Outcome.NotCurrent(v.version)
            val now = clock.instant()
            val inserted = tx.execute(
                "INSERT INTO terms_acceptances (account_id, version, accepted_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                account, v.version, now
            )
            if (inserted > 0) AuditLog.record(tx, account, AuditKind.TermsAccepted, now, method = v.version)
            Outcome.Accepted(statusIn(tx, account))
        }
        if (outcome is Outcome.Accepted) log.info("terms.accepted version={}", outcome.status.currentVersion)
        return outcome
    }

    /** Whether this person may create content now: always while enforcement is off. */
    suspend fun allows(account: UUID): Boolean {
        if (!enforced) return true
        return db.read { tx -> acceptedIn(tx, account, current(tx).version) }
    }

    /** For an automation that sends messages on the person's behalf, decided inside the caller's transaction. */
    fun allowsIn(tx: Tx, account: UUID): Boolean = !enforced || acceptedIn(tx, account, current(tx).version)

    companion object {
        const val URL = "https://cirava.tail95a261.ts.net/terms"
    }
}
