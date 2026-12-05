package com.cirava.backend.safety

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.backend.notifications.SmsMessage
import com.cirava.backend.notifications.SmsSendResult
import com.cirava.backend.notifications.TransactionalSmsProvider
import com.cirava.backend.notifications.NoSmsProvider
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Emergency contacts: the owner's list, and carrying a safety alert to it (Phase 18, 18-C).
 *
 * ### What this is not
 *
 * Not a route to emergency services. Cirava does not call 999, 112 or 911, and no message this sends
 * may imply that it did. The template below says who it is from and what happened, and leaves acting
 * on it to a person.
 *
 * ### The delivery claim
 *
 * `Sent` means the configured provider accepted the message and nothing more. `Delivered` is only
 * ever written from a provider receipt, which this deployment has no channel for yet — so no row
 * reaches `Delivered` today, and the product must not say "they were told", only "we sent it". With
 * no provider configured at all the row is `AwaitingRemoteCapability`, which says plainly that
 * nobody tried because nothing could.
 */
class EmergencyContactService(
    private val db: Db,
    private val clock: Clock,
    private val sms: TransactionalSmsProvider = NoSmsProvider,
    /** So a verification request wakes the person asked. Absent only in tests that predate it. */
    private val outbox: OutboxWriter? = null,
    /**
     * Email for contacts who don't use Cirava (5 Dec 2026). Null where this deployment has no email provider
     * or has switched contact email off: such a contact is then recorded as awaiting a channel, as before.
     */
    private val emailChannel: ContactEmailChannel? = null
) {
    private val log = LoggerFactory.getLogger(EmergencyContactService::class.java)

    sealed interface Failure {
        data class Invalid(val reason: String, val message: String) : Failure
        data object NotFound : Failure
        data class TooMany(val max: Int) : Failure
    }

    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val failure: Failure) : Outcome<Nothing>
    }

    // ---- the owner's list ------------------------------------------------------------------------

    suspend fun list(owner: UUID): List<EmergencyContact> = db.read { tx -> EmergencyContactStore.listFor(tx, owner) }

    /**
     * Adds a contact at the end of the owner's order.
     *
     * The count is enforced **here, in the transaction**, not in the UI: a cap a client could skip is
     * not a cap, and an unbounded list makes the escalation fan-out unbounded with it.
     */
    suspend fun add(
        owner: UUID,
        id: String,
        displayName: String,
        phone: String?,
        email: String?,
        accountId: String?
    ): Outcome<EmergencyContact> = db.transaction { tx ->
        val contactId = runCatching { UUID.fromString(id) }.getOrNull()
            ?: return@transaction Outcome.Refused(Failure.Invalid(EmergencyContactReasons.MALFORMED, "A contact id is a UUID."))

        // Idempotent on the client's own id, like every other create in this codebase: a retry after a
        // lost response is the same contact, not a second one.
        EmergencyContactStore.get(tx, owner, contactId)?.let { return@transaction Outcome.Ok(it) }

        if (EmergencyContactStore.countFor(tx, owner) >= EmergencyContact.MAX_CONTACTS) {
            return@transaction Outcome.Refused(Failure.TooMany(EmergencyContact.MAX_CONTACTS))
        }
        val now = clock.instant()
        val contact = runCatching {
            EmergencyContact(
                id = EmergencyContactId(contactId.toString()),
                owner = AccountId(owner.toString()),
                // A linked account is never trusted from the body beyond being a uuid; what it grants
                // is only the *possibility* of verification, never verification itself.
                account = accountId?.let { AccountId(it) },
                displayName = displayName.trim(),
                phone = phone?.trim()?.takeIf { it.isNotEmpty() },
                email = email?.trim()?.takeIf { it.isNotEmpty() },
                position = EmergencyContactStore.nextPosition(tx, owner),
                createdAt = now,
                updatedAt = now
            )
        }.getOrElse {
            // The domain's own `require`s are the validation, so there is one definition of a valid
            // contact rather than a second copy here that could drift from it.
            return@transaction Outcome.Refused(Failure.Invalid(EmergencyContactReasons.MALFORMED, it.message ?: "That contact isn't valid."))
        }
        EmergencyContactStore.insert(tx, contact)
        Outcome.Ok(contact)
    }.also { noticeAfterCommit(owner, it) }

    /** Whether this deployment can email contacts who don't use Cirava, so no screen promises a channel it lacks. */
    val emailAvailable: Boolean get() = emailChannel != null

    /** The owner's contacts whose address asked Cirava to stop emailing it, so the owner can see why. */
    suspend fun emailStopped(owner: UUID): Set<String> {
        val channel = emailChannel ?: return emptySet()
        return db.read { tx ->
            EmergencyContactStore.listFor(tx, owner)
                .filter { c -> c.account == null && c.email?.let { channel.isStopped(tx, it) } == true }
                .map { it.id.value }.toSet()
        }
    }

    /**
     * The one-time notice to an email-only contact, after the row is committed and never inside the transaction
     * (a provider call does not belong in a database lock). It can never undo the save: a contact whose notice
     * failed is still a contact, and the next edit tries the address again.
     */
    private suspend fun noticeAfterCommit(owner: UUID, outcome: Outcome<EmergencyContact>) {
        val channel = emailChannel ?: return
        val contact = (outcome as? Outcome.Ok)?.value ?: return
        runCatching { channel.noticeIfOwed(owner, contact) }
            .onFailure { log.info("safety.contact_notice contact={} reason={}", contact.id.value, it::class.simpleName) }
    }

    suspend fun edit(owner: UUID, id: String, displayName: String?, phone: String?, email: String?): Outcome<EmergencyContact> =
        db.transaction { tx ->
            val contactId = runCatching { UUID.fromString(id) }.getOrNull() ?: return@transaction Outcome.Refused(Failure.NotFound)
            val existing = EmergencyContactStore.get(tx, owner, contactId, forUpdate = true)
                ?: return@transaction Outcome.Refused(Failure.NotFound)
            val now = clock.instant()
            val updated = runCatching {
                existing.copy(
                    displayName = displayName?.trim() ?: existing.displayName,
                    phone = if (phone == null) existing.phone else phone.trim().takeIf { it.isNotEmpty() },
                    email = if (email == null) existing.email else email.trim().takeIf { it.isNotEmpty() },
                    updatedAt = now
                )
            }.getOrElse {
                return@transaction Outcome.Refused(Failure.Invalid(EmergencyContactReasons.MALFORMED, it.message ?: "That contact isn't valid."))
            }
            EmergencyContactStore.updateDetails(tx, updated)
            Outcome.Ok(updated)
        }.also { noticeAfterCommit(owner, it) }

    suspend fun remove(owner: UUID, id: String): Outcome<Unit> = db.transaction { tx ->
        val contactId = runCatching { UUID.fromString(id) }.getOrNull() ?: return@transaction Outcome.Refused(Failure.NotFound)
        if (EmergencyContactStore.delete(tx, owner, contactId) == 0) return@transaction Outcome.Refused(Failure.NotFound)
        // Positions are left with a gap rather than renumbered. A gap is invisible to the reader, and
        // renumbering would rewrite rows somebody may be looking at for no benefit they can see.
        Outcome.Ok(Unit)
    }

    /**
     * Rewrites the order.
     *
     * The submitted list must be exactly the owner's contacts — no additions, no omissions. A partial
     * reorder would leave positions that no longer describe an order, and accepting ids the owner does
     * not own would be a way to probe for other people's.
     */
    suspend fun reorder(owner: UUID, orderedIds: List<String>): Outcome<List<EmergencyContact>> = db.transaction { tx ->
        val mine = EmergencyContactStore.listFor(tx, owner)
        val wanted = orderedIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        if (wanted.size != orderedIds.size || wanted.toSet() != mine.map { UUID.fromString(it.id.value) }.toSet()) {
            return@transaction Outcome.Refused(
                Failure.Invalid(EmergencyContactReasons.INCOMPLETE_ORDER, "A reorder lists exactly your contacts, once each.")
            )
        }
        EmergencyContactStore.reorder(tx, owner, wanted, clock.instant())
        Outcome.Ok(EmergencyContactStore.listFor(tx, owner))
    }

    /**
     * Asks a contact who has a Cirava account whether they agree to be one.
     *
     * Only an account can be asked, which the domain already enforces. Moving to `Pending` here is
     * the honest state: the question has been put and nobody has answered.
     */
    suspend fun requestVerification(owner: UUID, id: String): Outcome<EmergencyContact> = db.transaction { tx ->
        val contactId = runCatching { UUID.fromString(id) }.getOrNull() ?: return@transaction Outcome.Refused(Failure.NotFound)
        val contact = EmergencyContactStore.get(tx, owner, contactId, forUpdate = true)
            ?: return@transaction Outcome.Refused(Failure.NotFound)
        val asked = contact.account
        if (asked == null) {
            return@transaction Outcome.Refused(
                Failure.Invalid(EmergencyContactReasons.NOT_AN_ACCOUNT, "Only a contact who uses Cirava can be asked to confirm.")
            )
        }
        if (contact.verification == EmergencyContactVerification.Verified) return@transaction Outcome.Ok(contact)
        val now = clock.instant()
        EmergencyContactStore.setVerification(tx, owner, contactId, EmergencyContactVerification.Pending, now, now)
        // The person asked has to *learn* they were asked (recovery audit R10). Before this the row
        // went to Pending and nothing told anybody, and no route let the contact see it: a request
        // nobody could ever answer. Identifiers only, as every wake-up.
        outbox?.append(
            tx, AGGREGATE, contactId.toString(), "EmergencyContactVerificationRequested",
            """{"contactId":"$contactId","ownerId":"$owner","accountId":"${asked.value}"}"""
        )
        Outcome.Ok(EmergencyContactStore.get(tx, owner, contactId)!!)
    }

    /** Alerts [account] was reached about as somebody's emergency contact, newest first (R9). */
    suspend fun alertsReaching(account: UUID): List<SafetyAlert> = db.read { tx ->
        EmergencyContactStore.alertIdsReaching(tx, account, ALERTS_READ_LIMIT).mapNotNull { SafetyStore.getAlert(tx, it) }
    }

    /** Requests to be somebody's emergency contact, waiting for [account] to answer. */
    suspend fun pendingRequests(account: UUID): List<Triple<UUID, UUID, Instant>> =
        db.read { tx -> EmergencyContactStore.pendingRequestsFor(tx, account) }

    /**
     * The contact's own answer.
     *
     * [responder] is the account answering and must be the linked account: somebody else agreeing on
     * their behalf is the whole thing this state exists to prevent.
     */
    suspend fun answerVerification(responder: UUID, owner: UUID, id: String, accept: Boolean): Outcome<EmergencyContact> =
        db.transaction { tx ->
            val contactId = runCatching { UUID.fromString(id) }.getOrNull() ?: return@transaction Outcome.Refused(Failure.NotFound)
            val contact = EmergencyContactStore.get(tx, owner, contactId, forUpdate = true)
                ?: return@transaction Outcome.Refused(Failure.NotFound)
            if (contact.account?.value != responder.toString()) return@transaction Outcome.Refused(Failure.NotFound)
            val now = clock.instant()
            val to = if (accept) EmergencyContactVerification.Verified else EmergencyContactVerification.Declined
            EmergencyContactStore.setVerification(tx, owner, contactId, to, now, now)
            Outcome.Ok(EmergencyContactStore.get(tx, owner, contactId)!!)
        }

    // ---- escalation ------------------------------------------------------------------------------

    /**
     * Which of the subject's contacts may be told about [cause], decided at **execution** time.
     *
     * Not at the time the contact was added, and not from anything a client sent. A contact whose
     * account vanished, whose verification was withdrawn, or who has no channel left is not eligible
     * now even though they were when somebody saved them.
     */
    fun eligible(tx: Tx, owner: UUID, cause: SafetyAlertCause): List<EmergencyContact> =
        EmergencyContactStore.listFor(tx, owner).filter { contact ->
            contact.isReachable && when (cause) {
                // Somebody pressed the button. Everybody the owner listed, because this is the moment
                // the list exists for and a verification state is not a reason to stay silent.
                SafetyAlertCause.HelpRequested -> true
                // A deadline passed, which is weaker evidence: the phone may simply be flat. Only
                // contacts who have agreed, or who were never askable because they are not users.
                // A contact who actively Declined is never told.
                // A deviation is weaker evidence still (docs/adr/0047): the same rule as a miss.
                is SafetyAlertCause.MissedCheckIn, is SafetyAlertCause.RouteDeviation ->
                    contact.verification != EmergencyContactVerification.Declined
            }
        }

    /**
     * Carries an alert to the subject's eligible contacts.
     *
     * Idempotent on the alert: `hasAnyDelivery` is checked first, so a maintenance pass that runs
     * twice, or a process that died between committing the alert and sending, does not tell
     * somebody's mother a second time.
     *
     * One contact's failure does not stop the others: each is recorded on its own row with its own
     * status, which is also what makes "which of my contacts actually got this" answerable.
     */
    suspend fun escalate(alert: SafetyAlert, subjectName: String?): Int {
        val alertId = runCatching { UUID.fromString(alert.id.value) }.getOrNull() ?: return 0
        val owner = runCatching { UUID.fromString(alert.subject.value) }.getOrNull() ?: return 0

        val contacts = db.transaction { tx ->
            if (EmergencyContactStore.hasAnyDelivery(tx, alertId)) return@transaction emptyList()
            val eligible = eligible(tx, owner, alert.cause)
            val now = clock.instant()
            // Pending rows committed **before** anything is sent. If this process dies now, the
            // intent survives and a later pass can see what was owed -- the alternative is a send
            // with no record, which is indistinguishable from never having tried.
            eligible.forEach { EmergencyContactStore.setDelivery(tx, alertId, UUID.fromString(it.id.value), DeliveryStatus.Pending, null, now) }
            eligible
        }
        if (contacts.isEmpty()) return 0

        // Who the message is about. A contact outside the circle has no other way to know, and "Someone asked
        // for help" is a message nobody can act on (5 Dec 2026). The owner chose these people for this moment.
        val sender = emailChannel?.let { ch -> db.read { tx -> ch.sender(tx, owner) } }
        val name = subjectName ?: sender?.displayName ?: db.read { tx ->
            tx.queryOne("SELECT display_name FROM accounts WHERE id = ?", owner) { it.getString(1) }
        }

        var carried = 0
        for (contact in contacts) {
            // A contact who uses Cirava is reached in the app (recovery audit R9). Before this they
            // were recorded `AwaitingRemoteCapability` with a comment saying the circle fan-out would
            // reach them -- it wakes the *circle*, which a contact is usually not in, and no route let
            // anyone outside the circle read the alert. Now the row and the wake-up are written in one
            // transaction: `Sent` means the server holds it for them and has asked their phone to look,
            // the same meaning it has for the circle, and never that anybody has read it.
            val linked = contact.account
            if (linked != null) {
                db.transaction { tx ->
                    EmergencyContactStore.setDelivery(tx, alertId, UUID.fromString(contact.id.value), DeliveryStatus.Sent, null, clock.instant())
                    outbox?.append(
                        tx, ALERT_AGGREGATE, alertId.toString(), "EmergencyContactAlerted",
                        """{"alertId":"$alertId","accountId":"${linked.value}"}"""
                    )
                }
                carried++
                log.info("safety.contact_delivery alert={} contact={} status={} channel=app", alertId, contact.id.value, DeliveryStatus.Sent)
                continue
            }
            val (status, reason) = carryOutside(contact, alert, name, sender)
            if (status == DeliveryStatus.Sent) carried++
            db.transaction { tx ->
                // The contact may have been deleted while this was in flight. The delivery row is
                // CASCADEd with it, so this update simply affects nothing -- a deletion mid-send is
                // handled by the schema rather than by a race check here.
                EmergencyContactStore.setDelivery(tx, alertId, UUID.fromString(contact.id.value), status, reason, clock.instant())
            }
            // Identifiers and a status. Never the number, never the message: a log that carried
            // either would make the safety log the most sensitive thing in the deployment.
            log.info("safety.contact_delivery alert={} contact={} status={}", alertId, contact.id.value, status)
        }
        return carried
    }

    /**
     * Reaches a contact who does not use Cirava: by text where this deployment can send one and a number exists;
     * otherwise, or when the text did not go, by email where an address exists. With no channel at all the row
     * says nobody tried (`AwaitingRemoteCapability`) rather than claiming a message nobody could send.
     */
    private suspend fun carryOutside(
        contact: EmergencyContact,
        alert: SafetyAlert,
        name: String?,
        sender: ContactEmailChannel.Sender?
    ): Pair<DeliveryStatus, String?> {
        val number = contact.phone
        val text: SmsSendResult = if (number == null) {
            SmsSendResult.NoProvider
        } else {
            runCatching { sms.send(SmsMessage(number, messageFor(alert, name), clock.instant())) }
                .getOrElse { SmsSendResult.RetryableFailure(it::class.simpleName ?: "SendThrew") }
        }
        if (text is SmsSendResult.Accepted) return DeliveryStatus.Sent to null

        val channel = emailChannel
        if (contact.email != null && channel != null && sender != null) {
            when (val r = channel.sendAlert(contact, alert, sender)) {
                ContactEmailChannel.Result.Sent -> {
                    log.info("safety.contact_delivery alert={} contact={} channel=email", alert.id.value, contact.id.value)
                    return DeliveryStatus.Sent to null
                }
                // Reported only when no text was tried: a text failure says more to the owner.
                ContactEmailChannel.Result.Stopped ->
                    if (text is SmsSendResult.NoProvider) return DeliveryStatus.Failed to EMAIL_STOPPED
                is ContactEmailChannel.Result.Failed ->
                    if (text is SmsSendResult.NoProvider) return DeliveryStatus.Failed to "Retryable:Email:${r.reason.take(30)}"
            }
        }
        return when (text) {
            is SmsSendResult.Accepted -> DeliveryStatus.Sent to null
            is SmsSendResult.RetryableFailure -> DeliveryStatus.Failed to "Retryable:${text.reason.take(40)}"
            is SmsSendResult.PermanentFailure -> DeliveryStatus.Failed to "Permanent:${text.reason.take(40)}"
            SmsSendResult.NoProvider -> DeliveryStatus.AwaitingRemoteCapability to null
        }
    }

    /**
     * What a contact actually receives.
     *
     * Deliberately plain, deliberately short enough for one SMS segment, and deliberately not a claim
     * that help is on its way. It says who, what and where to look -- and nothing about location,
     * which is the location grant's decision and not an alert's to leak.
     */
    private fun messageFor(alert: SafetyAlert, subjectName: String?): String {
        val who = subjectName?.take(40) ?: "Someone"
        return when (alert.cause) {
            SafetyAlertCause.HelpRequested ->
                "Cirava: $who asked for help just now. They listed you as an emergency contact. Please try to reach them."
            is SafetyAlertCause.MissedCheckIn ->
                "Cirava: $who did not confirm they were safe by the time they expected to. They listed you as an emergency contact."
            is SafetyAlertCause.RouteDeviation ->
                "Cirava: $who has gone well off the route they set out on. They listed you as an emergency contact. They may be fine; try to reach them."
        }.take(SmsMessage.MAX_TEXT)
    }

    companion object {
        const val AGGREGATE = "EmergencyContact"

        /** The delivery reason for an address that asked Cirava to stop emailing it. */
        const val EMAIL_STOPPED = "Permanent:EmailStopped"

        /** One wake-up per contact an alert reached in the app; the payload names exactly who. */
        const val ALERT_AGGREGATE = "EmergencyContactAlert"

        /** A contact's view is the recent past, not a history. */
        const val ALERTS_READ_LIMIT = 50
    }
}

object EmergencyContactReasons {
    const val MALFORMED = "EmergencyContactMalformed"
    const val NOT_FOUND = "EmergencyContactNotFound"
    const val TOO_MANY = "EmergencyContactTooMany"
    const val NOT_AN_ACCOUNT = "EmergencyContactNotAnAccount"
    const val INCOMPLETE_ORDER = "EmergencyContactIncompleteOrder"
}
