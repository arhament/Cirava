package com.cirava.backend.safety

import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.backend.infrastructure.Tokens
import com.cirava.backend.infrastructure.sha256Hex
import com.cirava.backend.notifications.EmailMessage
import com.cirava.backend.notifications.EmailSendResult
import com.cirava.backend.notifications.TransactionalEmailProvider
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Email to emergency contacts who don't use Cirava (5 Dec 2026, `docs/product/cirava-vs-life360.md` gap 1).
 *
 * Before this, such a contact was stored and never reached: no SMS provider is configured anywhere, and no
 * channel carried email. A listed contact who learns nothing when somebody asks for help is the worst kind of
 * safety feature, because the person who listed them believes they are covered.
 *
 * ### The rules
 *
 * - **A notice first.** The first time an address is saved as somebody's contact it gets one short email saying
 *   who added it and what it will receive, with a link to stop. Nobody should first hear of Cirava in the middle
 *   of somebody else's emergency.
 * - **Stop means stop.** Every email carries a link to a page where the recipient can stop Cirava's emergency
 *   emails to that address; a stopped address is never emailed again, by anybody, until it says otherwise.
 * - **The address is never stored here.** Only its SHA-256 (normalised to lower case), which is enough to honour
 *   "stop" and to remember which address a notice went to.
 * - **Not a claim of delivery.** [EmailSendResult.Sent] means the provider accepted it, which is all the delivery
 *   row may say.
 * - **No location.** Like the SMS text, an email says who and what, never where: where somebody is belongs to the
 *   location grant, and a contact who is not in the circle holds none.
 * - **Never emergency services.** Each email says plainly that Cirava has not contacted them.
 */
class ContactEmailChannel(
    private val db: Db,
    private val clock: Clock,
    private val email: TransactionalEmailProvider,
    /** Where the stop page lives, e.g. `https://cirava.example`; no trailing slash. */
    private val publicBase: String
) {
    private val log = LoggerFactory.getLogger(ContactEmailChannel::class.java)

    /** Who the email is about: the owner's chosen name if they set one, and the address they signed in with. */
    data class Sender(val displayName: String?, val email: String?) {
        /** How the email names them. Never blank: a message from "someone" is one nobody can act on. */
        val label: String get() = displayName?.takeIf { it.isNotBlank() }?.take(MAX_NAME) ?: email ?: "A Cirava user"
    }

    sealed interface Result {
        data object Sent : Result
        /** The address asked to stop. Final for this alert: retrying it is exactly what the person refused. */
        data object Stopped : Result
        data class Failed(val reason: String) : Result
    }

    fun sender(tx: Tx, owner: UUID): Sender =
        tx.queryOne("SELECT display_name, email FROM accounts WHERE id = ?", owner) { Sender(it.getString(1), it.getString(2)) }
            ?: Sender(null, null)

    fun isStopped(tx: Tx, address: String): Boolean =
        tx.queryOne("SELECT 1 FROM contact_email_stops WHERE email_hash = ?", hashOf(address)) { true } ?: false

    /** Whether each of these addresses has stopped emails, for the owner's screen. Keyed by the address given. */
    fun stoppedAmong(tx: Tx, addresses: Collection<String>): Set<String> =
        addresses.filter { isStopped(tx, it) }.toSet()

    /**
     * Sends the one-time notice for [contact] if it is owed: an email-only contact, an address not yet told
     * under this contact, not stopped. Safe to call after every add or edit; it decides for itself.
     */
    suspend fun noticeIfOwed(owner: UUID, contact: EmergencyContact) {
        val address = contact.email ?: return
        if (contact.account != null) return // reached in the app, and asked there
        val contactId = UUID.fromString(contact.id.value)
        val hash = hashOf(address)
        val (sender, owed) = db.read { tx ->
            val already = tx.queryOne("SELECT email_notice_hash FROM emergency_contacts WHERE id = ? AND owner_id = ?", contactId, owner) { it.getString(1) }
            sender(tx, owner) to (already != hash && !isStopped(tx, address))
        }
        if (!owed) return
        val token = issueToken(hash)
        val (subject, text) = noticeText(sender, contact.displayName, token)
        when (val r = send(address, subject, text)) {
            EmailSendResult.Sent -> db.transaction { tx ->
                tx.execute(
                    "UPDATE emergency_contacts SET email_notice_hash = ?, email_notice_at = ? WHERE id = ? AND owner_id = ?",
                    hash, clock.instant(), contactId, owner
                )
            }
            // Not recorded as sent, so the next edit (or the first alert) tries again. The contact still works.
            is EmailSendResult.Failed -> log.info("safety.contact_notice contact={} status=failed reason={}", contact.id.value, r.reason.take(40))
        }
    }

    /** Carries [alert] to [contact]'s address. The caller writes the delivery row from the result. */
    suspend fun sendAlert(contact: EmergencyContact, alert: SafetyAlert, sender: Sender): Result {
        val address = contact.email ?: return Result.Failed("NoAddress")
        val hash = hashOf(address)
        if (db.read { tx -> isStopped(tx, address) }) return Result.Stopped
        val token = issueToken(hash)
        val (subject, text) = alertText(sender, alert, token)
        return when (val r = send(address, subject, text)) {
            EmailSendResult.Sent -> Result.Sent
            is EmailSendResult.Failed -> Result.Failed(r.reason)
        }
    }

    // ---- the stop page -------------------------------------------------------------------------------------

    enum class LinkState { Active, Stopped, Unknown }

    fun stopLink(token: String) = "$publicBase/v1/contact-email/$token"

    suspend fun state(token: String): LinkState = db.read { tx ->
        val emailHash = emailHashFor(tx, token) ?: return@read LinkState.Unknown
        if (tx.queryOne("SELECT 1 FROM contact_email_stops WHERE email_hash = ?", emailHash) { true } == true) LinkState.Stopped else LinkState.Active
    }

    /** Stops ([stop] = true) or restarts emails to the address [token] was sent to. Unknown tokens change nothing. */
    suspend fun setStopped(token: String, stop: Boolean): LinkState = db.transaction { tx ->
        val emailHash = emailHashFor(tx, token) ?: return@transaction LinkState.Unknown
        if (stop) {
            tx.execute("INSERT INTO contact_email_stops (email_hash, stopped_at) VALUES (?, ?) ON CONFLICT (email_hash) DO NOTHING", emailHash, clock.instant())
            log.info("safety.contact_email stop")
            LinkState.Stopped
        } else {
            tx.execute("DELETE FROM contact_email_stops WHERE email_hash = ?", emailHash)
            log.info("safety.contact_email resume")
            LinkState.Active
        }
    }

    /**
     * Tokens older than [maxAge] are forgotten; a stop already recorded is not. A year is long enough for anybody
     * to find an old email and act on it.
     */
    suspend fun purgeTokens(maxAge: java.time.Duration = java.time.Duration.ofDays(TOKEN_DAYS)): Int =
        db.transaction { tx -> tx.execute("DELETE FROM contact_email_tokens WHERE created_at < ?", clock.instant().minus(maxAge)) }

    // ---- internals -----------------------------------------------------------------------------------------

    private fun emailHashFor(tx: Tx, token: String): String? {
        if (token.length !in 20..80 || !token.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        return tx.queryOne("SELECT email_hash FROM contact_email_tokens WHERE token_hash = ?", Tokens.hash(token)) { it.getString(1) }
    }

    private suspend fun issueToken(emailHash: String): String {
        val token = Tokens.opaque()
        db.transaction { tx ->
            tx.execute("INSERT INTO contact_email_tokens (token_hash, email_hash, created_at) VALUES (?, ?, ?)", Tokens.hash(token), emailHash, clock.instant())
        }
        return token
    }

    private suspend fun send(address: String, subject: String, text: String): EmailSendResult =
        try {
            email.send(EmailMessage(address, subject, text, clock.instant()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EmailSendResult.Failed(e::class.simpleName ?: "SendThrew")
        }

    private fun noticeText(sender: Sender, savedAs: String, token: String): Pair<String, String> {
        val who = sender.label
        val reply = sender.email?.takeIf { it != who }?.let { " ($it)" }.orEmpty()
        return "$who added you as an emergency contact on Cirava" to buildString {
            append("$who$reply has added you, as \"${savedAs.take(MAX_NAME)}\", to their emergency contacts in Cirava, a family safety app.\n\n")
            append("This means Cirava will email you if they ask for help in the app, or if they set a safety check-in and don't confirm they are safe in time. ")
            append("Cirava does not contact emergency services and will not email you for anything else.\n\n")
            append("You don't need to do anything, and you don't need the app. If you weren't expecting this, you may want to ask them about it.\n\n")
            append("Don't want these emails? Stop them here: ${stopLink(token)}\n")
        }
    }

    private fun alertText(sender: Sender, alert: SafetyAlert, token: String): Pair<String, String> {
        val who = sender.label
        val reply = sender.email?.takeIf { it != who }?.let { " ($it)" }.orEmpty()
        val at = TIME.format(alert.createdAt.atOffset(ZoneOffset.UTC))
        val (subject, what) = when (alert.cause) {
            SafetyAlertCause.HelpRequested ->
                "$who asked for help" to "$who$reply asked for help in Cirava at $at."
            is SafetyAlertCause.MissedCheckIn ->
                "$who didn't check in" to "$who$reply set a safety check-in in Cirava and did not confirm they were safe by $at. Their phone may simply be off or out of battery."
            is SafetyAlertCause.RouteDeviation ->
                "$who went off their planned route" to "$who$reply has gone well off the route they set out on (noticed at $at). They may be fine."
        }
        return "Cirava: $subject" to buildString {
            append(what).append("\n\n")
            append("They listed you as an emergency contact. Please try to reach them.\n\n")
            append("Cirava has not contacted emergency services. If you believe they are in danger, call your local emergency number.\n\n")
            append("Stop Cirava's emergency emails to this address: ${stopLink(token)}\n")
        }
    }

    companion object {
        const val MAX_NAME = 60
        const val TOKEN_DAYS = 365L
        private val TIME = DateTimeFormatter.ofPattern("HH:mm 'UTC' 'on' d MMM yyyy")

        /** Lower case and trimmed: `Mum@Example.com ` and `mum@example.com` are one person's inbox. */
        fun hashOf(address: String): String = sha256Hex(address.trim().lowercase())
    }
}
