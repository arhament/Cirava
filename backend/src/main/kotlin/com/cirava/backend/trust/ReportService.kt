package com.cirava.backend.trust

import com.cirava.backend.accounts.ProfileService
import com.cirava.backend.api.isUniqueViolation
import com.cirava.backend.messaging.MessagingService
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.contract.v1.ReportLimits
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportReceipt
import com.cirava.contract.v1.ReportStatuses
import com.cirava.contract.v1.ReportTargets
import com.cirava.contract.v1.SubmitReportRequest
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Reports (docs/security/trust-and-safety-audit.md, 2026-11-29).
 *
 * - **Only what the reporter can see can be reported**, decided by the same rules that let them see it: a person or
 *   their name or photo by the name rule (docs/adr/0053), a message by the conversation-history rule. Anything else is
 *   "not found", so a report cannot probe for accounts or messages.
 * - **The evidence is a copy** taken now: the message text and when it was sent, the name, the photo bytes. Deleting
 *   the message or the account later does not erase it; it is deleted with the report, 180 days after closing.
 * - **Nothing is said to the reported person**, and the reporter's id is read only by the moderator tool.
 * - **Never logged**: details, evidence, or who reported whom. The log line names the report id and target kind.
 * - A retry (same client id) and a second report of the same still-open thing return the first report.
 */
class ReportService(
    private val db: Db,
    private val clock: Clock,
    private val profiles: ProfileService,
    private val messaging: MessagingService
) {
    private val log = LoggerFactory.getLogger(ReportService::class.java)

    sealed interface Outcome {
        data class Ok(val receipt: ReportReceipt) : Outcome
        data class Invalid(val message: String) : Outcome
        /** Not something this person can see: no such person, message or photo, or not theirs to see. */
        data object NotFound : Outcome
    }

    private data class Evidence(
        val subject: UUID,
        val text: String? = null,
        val at: Instant? = null,
        val photo: ByteArray? = null,
        val conversationId: UUID? = null,
        val messageId: UUID? = null
    )

    suspend fun submit(actor: UUID, r: SubmitReportRequest): Outcome {
        val clientId = uuid(r.clientReportId) ?: return Outcome.Invalid("clientReportId is not an id.")
        if (r.target !in ReportTargets.ALL) return Outcome.Invalid("That isn't something that can be reported.")
        if (r.reason !in ReportReasons.ALL) return Outcome.Invalid("Choose a reason from the list.")
        val details = r.details?.trim()?.takeIf { it.isNotEmpty() }
        if (details != null && details.length > ReportLimits.MAX_DETAILS) return Outcome.Invalid("Keep the details under ${ReportLimits.MAX_DETAILS} characters.")

        val outcome = try {
            db.transaction { tx -> submitIn(tx, actor, clientId, r, details) }
        } catch (e: Exception) {
            // Two identical submissions at the same moment: the other one is the report.
            if (!e.isUniqueViolation()) throw e
            db.read { tx -> byClientId(tx, actor, clientId) }?.let { Outcome.Ok(receipt(it, already = true)) } ?: throw e
        }
        if (outcome is Outcome.Ok && !outcome.receipt.alreadyReceived) log.info("report.submitted id={} target={}", outcome.receipt.reportId, r.target)
        return outcome
    }

    private fun submitIn(tx: Tx, actor: UUID, clientId: UUID, r: SubmitReportRequest, details: String?): Outcome {
        byClientId(tx, actor, clientId)?.let { return Outcome.Ok(receipt(it, already = true)) }
        val evidence = when (r.target) {
            ReportTargets.MESSAGE -> {
                val conversation = uuid(r.conversationId) ?: return Outcome.Invalid("Name the conversation.")
                val message = uuid(r.messageId) ?: return Outcome.Invalid("Name the message.")
                val m = messaging.visibleMessage(tx, actor, conversation, message) ?: return Outcome.NotFound
                if (m.senderId == actor) return Outcome.Invalid("You can't report your own message.")
                Evidence(m.senderId, text = m.body, at = m.createdAt, conversationId = conversation, messageId = message)
            }
            else -> {
                val subject = uuid(r.accountId) ?: return Outcome.Invalid("Name the person.")
                if (subject == actor) return Outcome.Invalid("You can't report yourself.")
                if (!profiles.canSee(tx, actor, subject)) return Outcome.NotFound
                when (r.target) {
                    ReportTargets.DISPLAY_NAME -> Evidence(subject, text = profiles.nameFor(tx, actor, subject) ?: return Outcome.NotFound)
                    ReportTargets.PROFILE_PHOTO -> Evidence(subject, photo = profiles.photoFor(tx, actor, subject)?.second ?: return Outcome.NotFound)
                    else -> Evidence(subject, text = profiles.nameFor(tx, actor, subject))
                }
            }
        }
        openDuplicate(tx, actor, r.target, evidence.subject, evidence.messageId)?.let { return Outcome.Ok(receipt(it, already = true)) }

        val now = clock.instant()
        val id = UUID.randomUUID()
        tx.execute(
            """INSERT INTO reports (id, reporter_id, client_report_id, subject_id, target, reason, details, conversation_id, message_id,
                                    evidence_text, evidence_at, evidence_photo, status, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            id, actor, clientId, evidence.subject, r.target, r.reason, details, evidence.conversationId, evidence.messageId,
            evidence.text, evidence.at, evidence.photo, ReportStatuses.SUBMITTED, now, now
        )
        return Outcome.Ok(ReportReceipt(id.toString(), ReportStatuses.SUBMITTED))
    }

    /** Closed reports past the retention go, with their evidence and the reporter's id (owner, R1). */
    suspend fun runUpkeep(retention: Duration = Duration.ofDays(ReportLimits.CLOSED_RETENTION_DAYS)): Int = db.transaction { tx ->
        tx.execute("DELETE FROM reports WHERE closed_at IS NOT NULL AND closed_at < ?", clock.instant().minus(retention))
    }

    private data class Existing(val id: UUID, val status: String)

    private fun byClientId(tx: Tx, actor: UUID, clientId: UUID): Existing? =
        tx.queryOne("SELECT id, status FROM reports WHERE reporter_id = ? AND client_report_id = ?", actor, clientId) {
            Existing(it.getObject("id", UUID::class.java), it.getString("status"))
        }

    private fun openDuplicate(tx: Tx, actor: UUID, target: String, subject: UUID, messageId: UUID?): Existing? =
        tx.queryOne(
            """SELECT id, status FROM reports WHERE reporter_id = ? AND target = ? AND subject_id = ? AND closed_at IS NULL
               AND coalesce(message_id, '00000000-0000-0000-0000-000000000000'::uuid) = coalesce(?::uuid, '00000000-0000-0000-0000-000000000000'::uuid)""",
            actor, target, subject, messageId
        ) { Existing(it.getObject("id", UUID::class.java), it.getString("status")) }

    private fun receipt(e: Existing, already: Boolean) = ReportReceipt(e.id.toString(), e.status, alreadyReceived = already)

    private fun uuid(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }
}
