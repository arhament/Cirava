package com.cirava.backend.trust

import com.cirava.backend.accounts.AccountRepository
import com.cirava.backend.notifications.EmailMessage
import com.cirava.backend.notifications.TransactionalEmailProvider
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.sessions.SessionService
import com.cirava.contract.v1.ReportLimits
import com.cirava.contract.v1.ReportStatuses
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Moderation (docs/security/blocking-policy.md M1, approved 2026-11-29). Used only by the server-side `moderate`
 * command the owner runs; there is no route to it. Every decision names its moderator (from the server's own
 * configuration, never from a request) and a reason, and is written to `moderation_actions`. No action is ever taken
 * from the number of reports alone. Actions that limit an account are reversible (lift, unsuspend).
 */
class ModerationService(
    private val db: Db,
    private val clock: Clock,
    private val sessions: SessionService,
    private val email: TransactionalEmailProvider?,
    /** Who may moderate: names from configuration. Empty means nobody, so the tool refuses everything. */
    private val moderators: Set<String>
) {
    private val log = LoggerFactory.getLogger(ModerationService::class.java)

    enum class Decision { Dismiss, Warn, RemovePhoto, ResetName, Restrict, Suspend, Escalate }

    sealed interface Outcome {
        data object Done : Outcome
        data class Refused(val why: String) : Outcome
    }

    data class QueueItem(val id: UUID, val target: String, val reason: String, val status: String, val createdAt: Instant, val escalated: Boolean, val priorAboutSubject: Int) {
        fun ageDays(now: Instant): Long = Duration.between(createdAt, now).toDays()
    }

    data class ReportDetail(
        val id: UUID, val target: String, val reason: String, val status: String, val details: String?,
        val reporter: UUID?, val subject: UUID?, val evidenceText: String?, val evidenceAt: Instant?, val evidencePhoto: ByteArray?,
        val createdAt: Instant, val escalated: Boolean,
        /** Reports about the same person, by status: a pattern, not a verdict. */
        val subjectHistory: Map<String, Int>,
        /** Reports this reporter made, by status: to notice report abuse. */
        val reporterHistory: Map<String, Int>,
        val actions: List<String>
    )

    private fun allowed(moderator: String) = moderator in moderators

    suspend fun queue(moderator: String): List<QueueItem>? {
        if (!allowed(moderator)) return null
        return db.read { tx ->
            tx.query(
                """SELECT r.id, r.target, r.reason, r.status, r.created_at, r.escalated_at IS NOT NULL AS escalated,
                          (SELECT count(*) FROM reports o WHERE o.subject_id = r.subject_id AND o.id <> r.id) AS prior
                   FROM reports r WHERE r.closed_at IS NULL ORDER BY r.escalated_at IS NULL, r.created_at"""
            ) {
                QueueItem(it.getObject("id", UUID::class.java), it.getString("target"), it.getString("reason"), it.getString("status"),
                    it.getTimestamp("created_at").toInstant(), it.getBoolean("escalated"), it.getInt("prior"))
            }
        }
    }

    suspend fun show(moderator: String, reportId: UUID): ReportDetail? {
        if (!allowed(moderator)) return null
        return db.read { tx ->
            val r = tx.queryOne("SELECT * FROM reports WHERE id = ?", reportId) {
                ReportDetail(
                    it.getObject("id", UUID::class.java), it.getString("target"), it.getString("reason"), it.getString("status"), it.getString("details"),
                    it.getObject("reporter_id") as UUID?, it.getObject("subject_id") as UUID?, it.getString("evidence_text"),
                    it.getTimestamp("evidence_at")?.toInstant(), it.getBytes("evidence_photo"), it.getTimestamp("created_at").toInstant(),
                    it.getTimestamp("escalated_at") != null, emptyMap(), emptyMap(), emptyList()
                )
            } ?: return@read null
            r.copy(
                subjectHistory = r.subject?.let { s -> countsBy(tx, "subject_id", s) }.orEmpty(),
                reporterHistory = r.reporter?.let { s -> countsBy(tx, "reporter_id", s) }.orEmpty(),
                actions = tx.query("SELECT action, reason, moderator, created_at FROM moderation_actions WHERE report_id = ? ORDER BY created_at", reportId) {
                    "${it.getTimestamp("created_at").toInstant()} ${it.getString("action")} by ${it.getString("moderator")}: ${it.getString("reason")}"
                }
            )
        }
    }

    /** Takes a report into review. */
    suspend fun claim(moderator: String, reportId: UUID): Outcome {
        if (!allowed(moderator)) return Outcome.Refused("not a moderator")
        return db.transaction { tx ->
            val now = clock.instant()
            val status = tx.queryOne("SELECT status FROM reports WHERE id = ? AND closed_at IS NULL FOR UPDATE", reportId) { it.getString(1) }
                ?: return@transaction Outcome.Refused("no open report with that id")
            // Claiming twice is the same claim: one record (finding M-1/replay, 29 Nov 2026).
            if (status == ReportStatuses.UNDER_REVIEW) return@transaction Outcome.Done
            tx.execute("UPDATE reports SET status = ?, updated_at = ? WHERE id = ?", ReportStatuses.UNDER_REVIEW, now, reportId)
            record(tx, reportId, null, "Claim", "Taken into review", moderator, null, now)
            Outcome.Done
        }
    }

    /**
     * Decides a report. [reason] is required and is what the person is told when they are told anything. [days] is
     * the length of a restriction. Escalate keeps the report open; Dismiss closes it as Dismissed; every other
     * decision closes it as Actioned.
     */
    suspend fun decide(moderator: String, reportId: UUID, decision: Decision, reason: String, days: Long? = null): Outcome {
        if (!allowed(moderator)) return Outcome.Refused("not a moderator")
        val why = reason.trim()
        if (why.isEmpty() || why.length > 2000) return Outcome.Refused("a reason of 1 to 2000 characters is required")
        if (decision == Decision.Restrict && (days == null || days !in 1..90)) return Outcome.Refused("a restriction needs 1 to 90 days")
        var mail: EmailMessage? = null
        val outcome = db.transaction { tx ->
            val now = clock.instant()
            val subject = tx.queryOne("SELECT subject_id FROM reports WHERE id = ? AND closed_at IS NULL FOR UPDATE", reportId) { it.getObject("subject_id") as UUID? }
                ?: return@transaction Outcome.Refused("no open report with that id")
            val needsAccount = decision !in setOf(Decision.Dismiss, Decision.Escalate)
            if (needsAccount && subject == null) return@transaction Outcome.Refused("the reported account no longer exists; dismiss instead")
            var until: Instant? = null
            when (decision) {
                Decision.Dismiss, Decision.Escalate -> Unit
                Decision.Warn -> mail = warningFor(tx, subject!!, why, now)
                Decision.RemovePhoto -> tx.execute("DELETE FROM profile_photos WHERE account_id = ?", subject)
                Decision.ResetName -> tx.execute("UPDATE accounts SET display_name = NULL, updated_at = ? WHERE id = ?", now, subject)
                Decision.Restrict -> {
                    until = now.plus(Duration.ofDays(days!!))
                    tx.execute(
                        "INSERT INTO account_restrictions (account_id, until_at, created_at) VALUES (?, ?, ?) ON CONFLICT (account_id) DO UPDATE SET until_at = EXCLUDED.until_at",
                        subject, until, now
                    )
                }
                Decision.Suspend -> {
                    AccountRepository.lock(tx, subject!!, now, "Suspended by moderation")
                    sessions.revokeAllInTx(tx, subject, null, null, "suspended")
                }
            }
            when (decision) {
                Decision.Escalate -> tx.execute("UPDATE reports SET status = ?, escalated_at = ?, updated_at = ? WHERE id = ?", ReportStatuses.UNDER_REVIEW, now, now, reportId)
                Decision.Dismiss -> close(tx, reportId, ReportStatuses.DISMISSED, now)
                else -> close(tx, reportId, ReportStatuses.ACTIONED, now)
            }
            record(tx, reportId, subject, decision.name, why, moderator, until, now)
            Outcome.Done
        }
        // Mail after commit, never inside the transaction; a failed warning email is logged, the decision stands.
        mail?.let { m ->
            val sent = runCatching { email?.send(m) }
            // An exception or a provider's "failed" answer: logged by report id only (finding R-5).
            if (sent.isFailure || sent.getOrNull() is com.cirava.backend.notifications.EmailSendResult.Failed) log.warn("moderation.warn_email_failed report={}", reportId)
        }
        if (outcome == Outcome.Done) log.info("moderation.decided report={} decision={}", reportId, decision)
        return outcome
    }

    /** Ends a restriction or a suspension early. */
    suspend fun lift(moderator: String, account: UUID, reason: String): Outcome {
        if (!allowed(moderator)) return Outcome.Refused("not a moderator")
        val why = reason.trim().ifEmpty { return Outcome.Refused("a reason is required") }
        return db.transaction { tx ->
            val now = clock.instant()
            val restricted = tx.execute("DELETE FROM account_restrictions WHERE account_id = ?", account) > 0
            val unlocked = tx.execute("UPDATE accounts SET state = 'active', locked_at = NULL, locked_reason = NULL, updated_at = ? WHERE id = ? AND state = 'locked'", now, account) > 0
            if (!restricted && !unlocked) return@transaction Outcome.Refused("that account is neither restricted nor suspended")
            if (restricted) record(tx, null, account, "LiftRestriction", why, moderator, null, now)
            if (unlocked) record(tx, null, account, "Unsuspend", why, moderator, null, now)
            Outcome.Done
        }
    }

    /**
     * Moderation records follow the report they belong to (owner R1; finding R-2): they stay while the report is open
     * and go with it, 180 days after it closes. A record without a report (lift, unsuspend, or one whose report is
     * already gone) goes 180 days after it was written, except a suspension while the account stays suspended. Returns
     * the number of records removed. Also logs how many open reports are past [overdue] (finding R-1): reported, never
     * deleted.
     */
    suspend fun runUpkeep(retention: Duration = Duration.ofDays(ReportLimits.CLOSED_RETENTION_DAYS), overdue: Duration = Duration.ofDays(REVIEW_TARGET_DAYS)): Int = db.transaction { tx ->
        val now = clock.instant()
        val cutoff = now.minus(retention)
        tx.execute("DELETE FROM account_restrictions WHERE until_at < ?", now)
        val removed = tx.execute(
            """DELETE FROM moderation_actions m WHERE m.created_at < ?
               AND (m.report_id IS NULL OR EXISTS (SELECT 1 FROM reports r WHERE r.id = m.report_id AND r.closed_at IS NOT NULL AND r.closed_at < ?))
               AND NOT (m.action = 'Suspend' AND EXISTS (SELECT 1 FROM accounts a WHERE a.id = m.account_id AND a.state = 'locked'))""",
            cutoff, cutoff
        )
        val late = overdueCount(tx, now.minus(overdue))
        if (late > 0) log.warn("moderation.overdue open_reports={} older_than_days={}", late, overdue.toDays())
        removed
    }

    /** Open reports older than [before] (finding R-1). */
    fun overdueCount(tx: Tx, before: Instant): Int =
        tx.queryOne("SELECT count(*) FROM reports WHERE closed_at IS NULL AND created_at < ?", before) { it.getInt(1) } ?: 0

    companion object {
        /** How long a report should wait for review at most (recommended to the owner, 29 Nov 2026). */
        const val REVIEW_TARGET_DAYS = 14L
    }

    private fun warningFor(tx: Tx, account: UUID, why: String, now: Instant): EmailMessage? {
        val address = tx.queryOne("SELECT email FROM accounts WHERE id = ?", account) { it.getString(1) } ?: return null
        return EmailMessage(
            to = address,
            subject = "A message from Cirava about your account",
            text = "We reviewed something on your Cirava account and found it goes against our terms of use.\n\n$why\n\n" +
                "Please don't do this again; repeated or serious breaches can lead to your account being limited or closed. " +
                "If you think this is a mistake, reply to this email.",
            sentAt = now
        )
    }

    private fun close(tx: Tx, reportId: UUID, status: String, now: Instant) {
        tx.execute("UPDATE reports SET status = ?, closed_at = ?, updated_at = ? WHERE id = ?", status, now, now, reportId)
    }

    private fun record(tx: Tx, reportId: UUID?, account: UUID?, action: String, reason: String, moderator: String, until: Instant?, now: Instant) {
        tx.execute(
            "INSERT INTO moderation_actions (id, report_id, account_id, action, reason, moderator, until_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID(), reportId, account, action, reason, moderator, until, now
        )
    }

    private fun countsBy(tx: Tx, column: String, id: UUID): Map<String, Int> =
        tx.query("SELECT status, count(*) AS n FROM reports WHERE $column = ? GROUP BY status", id) { it.getString("status") to it.getInt("n") }.toMap()
}

/** Restrictions a moderator set (2026-11-29). */
object Restrictions {
    fun active(tx: Tx, account: UUID, now: Instant): Boolean =
        tx.queryOne("SELECT 1 FROM account_restrictions WHERE account_id = ? AND until_at > ?", account, now) { it.getInt(1) } != null
}
