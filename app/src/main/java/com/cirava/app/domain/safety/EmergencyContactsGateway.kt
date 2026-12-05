package com.cirava.app.domain.safety

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * The person's emergency contacts on the server (Phase 18, 18-C; recovery audit R5).
 *
 * Server-only on purpose: unlike a check-in, a contact list is not something the phone can usefully
 * keep on its own. Escalation happens on the server — it has to, because the case it exists for is a
 * phone that is off — so a contact that exists only on this phone would reach nobody, and showing it
 * as a contact would be a promise nothing keeps. Every call answers [ContactsResult.Unreachable]
 * rather than pretending when the server cannot be asked.
 */
interface EmergencyContactsGateway {
    suspend fun list(): ContactsResult<ContactList>
    suspend fun add(id: EmergencyContactId, displayName: String, phone: String?, email: String?, account: AccountId?): ContactsResult<EmergencyContact>
    suspend fun edit(id: EmergencyContactId, displayName: String, phone: String?, email: String?): ContactsResult<EmergencyContact>
    suspend fun remove(id: EmergencyContactId): ContactsResult<Unit>
    suspend fun reorder(ordered: List<EmergencyContactId>): ContactsResult<ContactList>

    /** Ask a contact who uses Cirava to confirm. Only meaningful for a contact with an account. */
    suspend fun requestVerification(id: EmergencyContactId): ContactsResult<EmergencyContact>

    /** Requests waiting for *this* person's answer: somebody else listed them. */
    suspend fun incomingRequests(): ContactsResult<List<IncomingContactRequest>>
    suspend fun answer(request: IncomingContactRequest, accept: Boolean): ContactsResult<Unit>

    /** Alerts that reached this person because somebody listed them as an emergency contact (R9). */
    suspend fun incomingAlerts(): ContactsResult<List<ContactAlert>>
}

data class ContactList(
    val contacts: List<EmergencyContact>,
    /** Whether this deployment can send an SMS at all, so the screen never implies a channel it lacks. */
    val smsAvailable: Boolean,
    /** Whether this deployment emails contacts who have an address and no Cirava account (5 Dec 2026). */
    val emailAvailable: Boolean = false,
    /** Contacts whose address asked Cirava, through the link in an email, not to be emailed again. */
    val emailStopped: Set<EmergencyContactId> = emptySet()
)

data class IncomingContactRequest(val contactId: EmergencyContactId, val owner: AccountId, val askedAt: Instant)

sealed interface ContactsResult<out T> {
    data class Ok<T>(val value: T) : ContactsResult<T>

    /** The server answered no, with its own words for why. */
    data class Refused(val message: String) : ContactsResult<Nothing>

    /** The server could not be asked. Never the same thing as an empty list. */
    data object Unreachable : ContactsResult<Nothing>
}

/**
 * An alert this person was reached about as somebody's emergency contact. Who (an account id, named
 * on screen only through a shared circle), why, when, and whether it has since been resolved.
 */
data class ContactAlert(
    val alertId: SafetyAlertId,
    val subject: AccountId,
    val reason: SafetyAlertReason,
    val createdAt: Instant,
    val resolved: Boolean
)
