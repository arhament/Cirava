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
    private val moderators: Set<String>,
    /** Where to alert the owner about overdue reports (CIRAVA_CONTACT_EMAIL); null sends no alert. */
    private val ownerAlertEmail: String? = null
) {
    /** When the last overdue alert went out; at most one a day (in memory: a restart may send one more). */
    @Volatile private var lastOverdueAlert: Instant? = null

    /** The person's own notice choice for one decision (owner R-4): notify, or a documented exception. */
    data class Notice(val send: Boolean = true, val skipReason: String? = null) {
        companion object { val Send = Notice() }
    }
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

    sealed interface ContactOutcome {
        data class Found(val email: String) : ContactOutcome
        data class Refused(val why: String) : ContactOutcome
    }

    /**
     * The reporter's email, to reply in a danger case (terms section 9): only for an open report, only with a reason,
     * and recorded as ContactViewed against the reporter (never exported; the reported person learns nothing).
     */
    suspend fun reporterContact(moderator: String, reportId: UUID, reason: String): ContactOutcome {
        if (!allowed(moderator)) return ContactOutcome.Refused("not a moderator")
        val why = reason.trim()
        if (why.isEmpty() || why.length > 2000) return ContactOutcome.Refused("a reason (1 to 2000 characters) is required")
        return db.transaction { tx ->
            val reporter = tx.queryOne("SELECT reporter_id FROM reports WHERE id = ? AND closed_at IS NULL", reportId) { it.getObject(1) as UUID? }
                ?: return@transaction ContactOutcome.Refused("no open report with that id, or its reporter's account is gone")
            val email = tx.queryOne("SELECT email FROM accounts WHERE id = ? AND email_verified_at IS NOT NULL", reporter) { it.getString(1) }
                ?: return@transaction ContactOutcome.Refused("the reporter has no verified email")
            record(tx, reportId, reporter, "ContactViewed", why, moderator, null, clock.instant())
            ContactOutcome.Found(email)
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
     * Decides a report. [reason] is required and is the general explanation the person reads (emailed and in their data
     * export); [note] is the moderator's private note, never shown to anyone else. [days] is the length of a restriction.
     * Every decision that changes the account is emailed to the person (owner R-4) unless [notice] is a documented
     * exception (a safety risk or an open investigation), whose reason is recorded. Escalate keeps the report open;
     * Dismiss closes it as Dismissed and tells nobody; every other decision closes it as Actioned.
     */
    suspend fun decide(moderator: String, reportId: UUID, decision: Decision, reason: String, days: Long? = null, note: String? = null, notice: Notice = Notice.Send): Outcome {
        if (!allowed(moderator)) return Outcome.Refused("not a moderator")
        val why = reason.trim()
        if (why.isEmpty() || why.length > 2000) return Outcome.Refused("a reason of 1 to 2000 characters is required")
        if (decision == Decision.Restrict && (days == null || days !in 1..90)) return Outcome.Refused("a restriction needs 1 to 90 days")
        invalidNotice(notice)?.let { return it }
        val private = note?.trim()?.takeIf { it.isNotEmpty() }
        if (private != null && private.length > 2000) return Outcome.Refused("a note is at most 2000 characters")
        var pending: Pair<UUID, EmailMessage>? = null
        val outcome = db.transaction { tx ->
            val now = clock.instant()
            val subject = tx.queryOne("SELECT subject_id FROM reports WHERE id = ? AND closed_at IS NULL FOR UPDATE", reportId) { it.getObject("subject_id") as UUID? }
                ?: return@transaction Outcome.Refused("no open report with that id")
            val needsAccount = decision !in setOf(Decision.Dismiss, Decision.Escalate)
            if (needsAccount && subject == null) return@transaction Outcome.Refused("the reported account no longer exists; dismiss instead")
            var until: Instant? = null
            when (decision) {
                Decision.Dismiss, Decision.Escalate, Decision.Warn -> Unit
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
            val actionId = record(tx, reportId, subject, decision.name, why, moderator, until, now, private)
            if (needsAccount) pending = noticeFor(tx, actionId, subject!!, decision.name, why, until, notice, now)
            Outcome.Done
        }
        pending?.let { (actionId, message) -> deliver(actionId, message) }
        if (outcome == Outcome.Done) log.info("moderation.decided report={} decision={}", reportId, decision)
        return outcome
    }

    /** Ends a restriction or a suspension early, and tells the person (unless a documented exception). */
    suspend fun lift(moderator: String, account: UUID, reason: String, note: String? = null, notice: Notice = Notice.Send): Outcome {
        if (!allowed(moderator)) return Outcome.Refused("not a moderator")
        val why = reason.trim().ifEmpty { return Outcome.Refused("a reason is required") }
        invalidNotice(notice)?.let { return it }
        val private = note?.trim()?.takeIf { it.isNotEmpty() }
        val pending = mutableListOf<Pair<UUID, EmailMessage>>()
        val outcome = db.transaction { tx ->
            val now = clock.instant()
            val restricted = tx.execute("DELETE FROM account_restrictions WHERE account_id = ?", account) > 0
            val unlocked = tx.execute("UPDATE accounts SET state = 'active', locked_at = NULL, locked_reason = NULL, updated_at = ? WHERE id = ? AND state = 'locked'", now, account) > 0
            if (!restricted && !unlocked) return@transaction Outcome.Refused("that account is neither restricted nor suspended")
            if (restricted) noticeFor(tx, record(tx, null, account, "LiftRestriction", why, moderator, null, now, private), account, "LiftRestriction", why, null, notice, now)?.let { pending += it }
            if (unlocked) noticeFor(tx, record(tx, null, account, "Unsuspend", why, moderator, null, now, private), account, "Unsuspend", why, null, notice, now)?.let { pending += it }
            Outcome.Done
        }
        pending.forEach { (id, m) -> deliver(id, m) }
        return outcome
    }

    private fun invalidNotice(notice: Notice): Outcome? {
        if (notice.send) return null
        val r = notice.skipReason?.trim().orEmpty()
        return if (r.isEmpty() || r.length > 500) Outcome.Refused("not notifying needs a documented reason (1 to 500 characters)") else null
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
        removed to late
    }.let { (removed, late) ->
        alertOwnerIfOverdue(late, overdue)
        removed
    }

    /** Emails the owner once a day while reports wait longer than the review target (owner, 29 Nov 2026). A target, not a deadline. */
    private suspend fun alertOwnerIfOverdue(late: Int, overdue: Duration) {
        val to = ownerAlertEmail?.takeIf { it.isNotBlank() } ?: return
        if (late == 0) return
        val now = clock.instant()
        lastOverdueAlert?.let { if (Duration.between(it, now) < Duration.ofDays(1)) return }
        lastOverdueAlert = now
        val sent = runCatching { email?.send(EmailMessage(to, "Cirava: reports waiting for review",
            "$late report(s) have waited more than ${overdue.toDays()} days for review.\n\nOn the server: sudo cirava-moderate queue\n\nThis is a review target, not a deadline.", now)) }
        if (sent.isFailure || sent.getOrNull() is com.cirava.backend.notifications.EmailSendResult.Failed) log.warn("moderation.overdue_alert_failed")
    }

    /** Open reports older than [before] (finding R-1). */
    fun overdueCount(tx: Tx, before: Instant): Int =
        tx.queryOne("SELECT count(*) FROM reports WHERE closed_at IS NULL AND created_at < ?", before) { it.getInt(1) } ?: 0

    companion object {
        /** How long a report should wait for review at most (recommended to the owner, 29 Nov 2026). */
        const val REVIEW_TARGET_DAYS = 14L
    }

    /**
     * The email for one decision about [account] (owner R-4), or null with the record marked: Skipped when the
     * moderator documented an exception, or when the account has no verified address. Says what happened, the general
     * reason, and how to appeal. Never the reporter, never the evidence, never the private note.
     */
    private fun noticeFor(tx: Tx, actionId: UUID, account: UUID, action: String, why: String, until: Instant?, notice: Notice, now: Instant): Pair<UUID, EmailMessage>? {
        if (!notice.send) {
            tx.execute("UPDATE moderation_actions SET notice = 'Skipped', notice_skip_reason = ? WHERE id = ?", notice.skipReason!!.trim(), actionId)
            return null
        }
        val address = tx.queryOne("SELECT email FROM accounts WHERE id = ? AND email_verified_at IS NOT NULL", account) { it.getString(1) }
        if (address == null) {
            tx.execute("UPDATE moderation_actions SET notice = 'Skipped', notice_skip_reason = 'No verified email address' WHERE id = ?", actionId)
            return null
        }
        return actionId to EmailMessage(address, "About your Cirava account", ModerationNotices.text(action, why, until), now)
    }

    /** Sends after the decision is committed; the record says Sent or Failed, and a failure is logged (R-5). */
    private suspend fun deliver(actionId: UUID, message: EmailMessage) {
        val sent = runCatching { email?.send(message) }
        val failed = email == null || sent.isFailure || sent.getOrNull() is com.cirava.backend.notifications.EmailSendResult.Failed
        if (failed) log.warn("moderation.notice_failed action={}", actionId)
        db.transaction { tx -> tx.execute("UPDATE moderation_actions SET notice = ? WHERE id = ?", if (failed) "Failed" else "Sent", actionId) }
    }

    private fun close(tx: Tx, reportId: UUID, status: String, now: Instant) {
        tx.execute("UPDATE reports SET status = ?, closed_at = ?, updated_at = ? WHERE id = ?", status, now, now, reportId)
    }

    private fun record(tx: Tx, reportId: UUID?, account: UUID?, action: String, reason: String, moderator: String, until: Instant?, now: Instant, note: String? = null): UUID {
        val id = UUID.randomUUID()
        tx.execute(
            "INSERT INTO moderation_actions (id, report_id, account_id, action, reason, moderator, until_at, created_at, private_note) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, reportId, account, action, reason, moderator, until, now, note
        )
        return id
    }

    private fun countsBy(tx: Tx, column: String, id: UUID): Map<String, Int> =
        tx.query("SELECT status, count(*) AS n FROM reports WHERE $column = ? GROUP BY status", id) { it.getString("status") to it.getInt("n") }.toMap()
}

/** The words of each moderation notice (owner R-4, 29 Nov 2026). Pure, so every wording is tested. */
object ModerationNotices {
    const val APPEAL = "If you think we got this wrong, reply to this email within 30 days and someone will look at it again. " +
        "We never tell anyone who made a report, and we don't share what was reported."
    const val DANGER = "If you're in danger right now, call your local emergency number. Cirava doesn't contact emergency services."

    fun text(action: String, reason: String, until: Instant?): String {
        val what = when (action) {
            "Warn" -> "We reviewed something on your Cirava account and found that it goes against our Terms of Use. This is a warning; " +
                "repeated or serious breaches can lead to your account being limited or paused."
            "RemovePhoto" -> "We removed your profile photo because it goes against our Terms of Use. You can choose another photo."
            "ResetName" -> "We cleared your display name because it goes against our Terms of Use. You can choose another name."
            "Restrict" -> "For a time, until ${until} (UTC), you can't start new direct conversations, add a profile photo or change your name. " +
                "Everything else, including location sharing and safety features, keeps working."
            "Suspend" -> "We've paused your Cirava account because of a serious or repeated breach of our Terms of Use. While it's paused you can't sign in."
            "LiftRestriction" -> "The limit on your Cirava account has ended early. You can start conversations and change your photo and name again."
            "Unsuspend" -> "Your Cirava account is active again. You can sign in."
            else -> "We took an action on your Cirava account."
        }
        val tail = if (action == "LiftRestriction" || action == "Unsuspend") DANGER else "$APPEAL\n\n$DANGER"
        return "$what\n\nWhy: $reason\n\n$tail"
    }
}

/** Restrictions a moderator set (2026-11-29). */
object Restrictions {
    fun active(tx: Tx, account: UUID, now: Instant): Boolean =
        tx.queryOne("SELECT 1 FROM account_restrictions WHERE account_id = ? AND until_at > ?", account, now) { it.getInt(1) } != null
}
