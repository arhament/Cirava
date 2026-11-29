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
 * ```
 * docker exec -e CIRAVA_MODERATOR=owner cirava-backend-1 /app/bin/backend moderate queue
 * ... moderate show <report-id> [--photo <file>]
 * ... moderate claim <report-id>
 * ... moderate decide <report-id> <Dismiss|Warn|RemovePhoto|ResetName|Restrict|Suspend|Escalate> "<reason>" [--days N]
 * ... moderate lift <account-id> "<reason>"
 * ```
 *
 * The moderator is CIRAVA_MODERATOR and must be listed in CIRAVA_MODERATORS on the server. Nothing is printed to a log;
 * report contents go only to this terminal.
 */
object ModerateCommand {
    fun moderatorsFromEnvironment(): Set<String> =
        System.getenv("CIRAVA_MODERATORS").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun run(config: BackendConfig, args: List<String>, out: PrintStream): Int {
        val db = Db.open(config.database)
        return try {
            val email: TransactionalEmailProvider = when (config.email.provider) {
                "brevo" -> BrevoEmailProvider(config.email.apiKey!!, config.email.fromAddress!!, config.email.fromName, io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO))
                else -> LocalSinkEmailProvider()
            }
            val clock = Clock.systemUTC()
            val service = ModerationService(db, clock, SessionService(db, config.auth, clock), email, moderatorsFromEnvironment())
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
                q.forEach { out.println("${it.id}  ${it.createdAt}  ${it.status}${if (it.escalated) " ESCALATED" else ""}  ${it.target}  ${it.reason}  (other reports about this person: ${it.priorAboutSubject})") }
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
                done(out, service.decide(moderator, report, decision, args.getOrNull(3).orEmpty(), days))
            }
            "lift" -> done(out, service.lift(moderator, id(args.getOrNull(1)) ?: return@runBlocking refuse(out, "lift <account-id> <reason>"), args.getOrNull(2).orEmpty()))
            else -> refuse(out, "usage: moderate queue | show <id> [--photo file] | claim <id> | decide <id> <decision> <reason> [--days N] | lift <account-id> <reason>")
        }
    }

    private fun done(out: PrintStream, o: ModerationService.Outcome): Int = when (o) {
        ModerationService.Outcome.Done -> { out.println("Done."); 0 }
        is ModerationService.Outcome.Refused -> refuse(out, o.why)
    }

    private fun refuse(out: PrintStream, why: String): Int { out.println("Refused: $why"); return 2 }
}
