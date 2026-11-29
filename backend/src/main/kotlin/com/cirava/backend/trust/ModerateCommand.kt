package com.cirava.backend.trust

import com.cirava.backend.infrastructure.BackendConfig
import com.cirava.backend.notifications.BrevoEmailProvider
import com.cirava.backend.notifications.LocalSinkEmailProvider
import com.cirava.backend.notifications.TransactionalEmailProvider
import com.cirava.backend.persistence.Db
import com.cirava.backend.sessions.SessionService
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.time.Clock
import java.util.UUID

/**
 * `moderate`: the owner's moderation tool (docs/security/blocking-policy.md M1). Runs inside the backend container:
 *
 * Run through the host wrapper `infra/selfhost/scripts/cirava-moderate` (sudo), which passes the invoking login as
 * CIRAVA_MODERATOR and records every use in the host journal. Directly, for reference:
 *
 * ```
 * docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate queue
 * ... moderate show <report-id> [--photo <file>]
 * ... moderate claim <report-id>
 * ... moderate decide <report-id> <Dismiss|Warn|RemovePhoto|ResetName|Restrict|Suspend|Escalate> "<reason>" [--days N]
 * ... moderate lift <account-id> "<reason>"
 * ... moderate contact <report-id> "<reason>"     (the reporter's email, for a danger case; recorded)
 * ```
 *
 * The moderator is CIRAVA_MODERATOR and must be listed in [MODERATORS_FILE]. Nothing is printed to a log;
 * report contents go only to this terminal.
 */
object ModerateCommand {
    /**
     * Who may moderate: one name per line in a file the server's owner controls, mounted read-only into the container
     * (finding M-1, 29 Nov 2026). Never an environment variable: `docker exec -e` could set one per command and
     * appoint anybody. A missing or unreadable file means nobody may moderate.
     */
    const val MODERATORS_FILE = "/run/secrets/moderators"

    fun moderatorsFromFile(path: String = MODERATORS_FILE): Set<String> =
        runCatching { java.io.File(path).readLines() }.getOrDefault(emptyList())
            .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() && it.length <= 64 }.toSet()


    fun run(config: BackendConfig, args: List<String>, out: PrintStream): Int {
        val db = Db.open(config.database)
        return try {
            val email: TransactionalEmailProvider = when (config.email.provider) {
                "brevo" -> BrevoEmailProvider(config.email.apiKey!!, config.email.fromAddress!!, config.email.fromName, io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO))
                else -> LocalSinkEmailProvider()
            }
            val clock = Clock.systemUTC()
            val service = ModerationService(db, clock, SessionService(db, config.auth, clock), email, moderatorsFromFile())
            run(service, System.getenv("CIRAVA_MODERATOR").orEmpty(), args, out)
        } finally { db.close() }
    }

    /** The command itself, separate from wiring so it is tested against a real database. Returns the exit code. */
    fun run(service: ModerationService, moderator: String, args: List<String>, out: PrintStream): Int = runBlocking {
        fun id(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        when (args.firstOrNull()) {
            "queue" -> {
                val q = service.queue(moderator) ?: return@runBlocking refuse(out, "not a moderator")
                if (q.isEmpty()) out.println("No open reports.")
                val now = java.time.Instant.now()
                q.forEach {
                    val age = it.ageDays(now)
                    val late = if (age >= ModerationService.REVIEW_TARGET_DAYS) " OVERDUE" else ""
                    out.println("${it.id}  ${it.createdAt} (${age} d)${late}  ${it.status}${if (it.escalated) " ESCALATED" else ""}  ${it.target}  ${it.reason}  (other reports about this person: ${it.priorAboutSubject})")
                }
                0
            }
            "show" -> {
                val r = service.show(moderator, id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "show <report-id>")) ?: return@runBlocking refuse(out, "no such report, or not a moderator")
                out.println("Report ${r.id}: ${r.target}, ${r.reason}, ${r.status}${if (r.escalated) ", escalated" else ""}, ${r.createdAt}")
                out.println("Reported account: ${r.subject ?: "(deleted)"}")
                out.println("Reporter: ${r.reporter ?: "(deleted)"}")
                r.details?.let { out.println("Reporter's words: $it") }
                r.evidenceText?.let { out.println("Evidence${r.evidenceAt?.let { a -> " (sent $a)" } ?: ""}: $it") }
                r.evidencePhoto?.let { bytes ->
                    val file = args.indexOf("--photo").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
                    if (file != null) { java.io.File(file).writeBytes(bytes); out.println("Photo evidence written to $file") } else out.println("Photo evidence: ${bytes.size} bytes (add --photo <file> to save it)")
                }
                out.println("Reports about this person: ${r.subjectHistory}")
                out.println("Reports this reporter made: ${r.reporterHistory}")
                r.actions.forEach { out.println("  $it") }
                0
            }
            "claim" -> done(out, service.claim(moderator, id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "claim <report-id>")))
            "decide" -> {
                val report = id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "decide <report-id> <decision> <reason> [--days N]")
                val decision = runCatching { ModerationService.Decision.valueOf(args.getOrNull(2).orEmpty()) }.getOrNull()
                    ?: return@runBlocking refuse(out, "decision is one of ${ModerationService.Decision.entries.joinToString()}")
                val days = args.indexOf("--days").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toLongOrNull() }
                done(out, service.decide(moderator, report, decision, args.getOrNull(3).orEmpty(), days, option(args, "--note"), notice(args)))
            }
            "contact" -> {
                val report = id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "contact <report-id> <reason>")
                when (val o = service.reporterContact(moderator, report, args.getOrNull(2).orEmpty())) {
                    is ModerationService.ContactOutcome.Found -> { out.println("Reporter's email (recorded as viewed): ${o.email}"); 0 }
                    is ModerationService.ContactOutcome.Refused -> refuse(out, o.why)
                }
            }
            "lift" -> done(out, service.lift(moderator, id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "lift <account-id> <reason>"), args.getOrNull(2).orEmpty(), option(args, "--note"), notice(args)))
            else -> refuse(out, "usage: moderate queue | show <id> [--photo file] | claim <id> | decide <id> <decision> <reason> [--days N] [--note <private>] [--no-notify <why>] | lift <account-id> <reason> [--note <private>] [--no-notify <why>] | contact <report-id> <reason>")
        }
    }

    private fun option(args: List<String>, name: String): String? = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }

    /** `--no-notify "<documented reason>"`: an exception to telling the person (owner R-4); the reason is required. */
    private fun notice(args: List<String>): ModerationService.Notice =
        if ("--no-notify" in args) ModerationService.Notice(send = false, skipReason = option(args, "--no-notify")) else ModerationService.Notice.Send

    private fun done(out: PrintStream, o: ModerationService.Outcome): Int = when (o) {
        ModerationService.Outcome.Done -> { out.println("Done."); 0 }
        is ModerationService.Outcome.Refused -> refuse(out, o.why)
    }

    private fun refuse(out: PrintStream, why: String): Int { out.println("Refused: $why"); return 2 }
}
