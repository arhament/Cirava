package com.cirava.backend.safety

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Emergency contacts and what was actually sent to them (Phase 18, 18-C).
 *
 * Every read is scoped by owner. A contact list is among the more sensitive things Cirava holds —
 * it is a short list of the people somebody trusts most — and there is no query here that can return
 * another account's rows, so a service bug cannot become a disclosure.
 */
object EmergencyContactStore {

    private const val COLUMNS =
        "id, owner_id, account_id, display_name, phone, email, position, verification, verified_at, created_at, updated_at"

    /** The owner's list, in the order they chose. */
    fun listFor(tx: Tx, owner: UUID): List<EmergencyContact> =
        tx.query("SELECT $COLUMNS FROM emergency_contacts WHERE owner_id = ? ORDER BY position", owner) { it.toContact() }

    /**
     * One contact, **scoped by owner**.
     *
     * The owner is part of the lookup rather than checked afterwards: a caller cannot forget the
     * check if there is no way to express the unchecked query.
     */
    fun get(tx: Tx, owner: UUID, id: UUID, forUpdate: Boolean = false): EmergencyContact? =
        tx.queryOne(
            "SELECT $COLUMNS FROM emergency_contacts WHERE owner_id = ? AND id = ?" + if (forUpdate) " FOR UPDATE" else "",
            owner, id
        ) { it.toContact() }

    /**
     * Requests waiting for [account]'s answer: rows in **other people's** lists that link this account
     * and are `Pending`. The one read here not scoped by owner, and deliberately narrow — it returns
     * who asked, which row, and when, never the name or number the owner wrote down about them.
     */
    fun pendingRequestsFor(tx: Tx, account: UUID): List<Triple<UUID, UUID, Instant>> =
        tx.query(
            "SELECT id, owner_id, updated_at FROM emergency_contacts WHERE account_id = ? AND verification = 'Pending' ORDER BY updated_at DESC",
            account
        ) { Triple(it.getObject("id", UUID::class.java), it.getObject("owner_id", UUID::class.java), it.getTimestamp("updated_at").toInstant()) }

    /**
     * Alerts [account] was reached about as somebody's emergency contact (recovery audit R9), newest
     * first. Only through a delivery row on a contact that **still** links this account: a contact
     * removed from the list, or an account unlinked by V019, sees nothing more -- the row and its
     * deliveries are gone, so there is no path left to the alert.
     *
     * Returns the alert and nothing the owner wrote about the contact.
     */
    fun alertIdsReaching(tx: Tx, account: UUID, limit: Int): List<UUID> =
        tx.query(
            """SELECT d.alert_id FROM emergency_contact_deliveries d
               JOIN emergency_contacts c ON c.id = d.contact_id
               JOIN safety_alerts a ON a.id = d.alert_id
               WHERE c.account_id = ?
               ORDER BY a.created_at DESC LIMIT ?""",
            account, limit
        ) { it.getObject("alert_id", UUID::class.java) }

    /** The accounts an alert reached as somebody's emergency contact: the same path as [alertIdsReaching], the other way. */
    fun accountsReached(tx: Tx, alertId: UUID): Set<UUID> =
        tx.query(
            """SELECT DISTINCT c.account_id FROM emergency_contact_deliveries d
               JOIN emergency_contacts c ON c.id = d.contact_id
               WHERE d.alert_id = ? AND c.account_id IS NOT NULL""",
            alertId
        ) { it.getObject("account_id", UUID::class.java) }.toSet()

    fun countFor(tx: Tx, owner: UUID): Int =
        tx.queryOne("SELECT count(*) FROM emergency_contacts WHERE owner_id = ?", owner) { it.getInt(1) } ?: 0

    /** The next free position, so a new contact lands at the end of the owner's order. */
    fun nextPosition(tx: Tx, owner: UUID): Int =
        tx.queryOne("SELECT coalesce(max(position) + 1, 0) FROM emergency_contacts WHERE owner_id = ?", owner) { it.getInt(1) } ?: 0

    fun insert(tx: Tx, contact: EmergencyContact) {
        tx.execute(
            """INSERT INTO emergency_contacts ($COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            UUID.fromString(contact.id.value), UUID.fromString(contact.owner.value),
            contact.account?.let { UUID.fromString(it.value) },
            contact.displayName, contact.phone, contact.email, contact.position,
            contact.verification.name, contact.verifiedAt, contact.createdAt, contact.updatedAt
        )
    }

    /**
     * Updates the fields an owner may edit.
     *
     * Not `position` and not `verification`: reordering is its own operation because it moves several
     * rows together, and verification is never set by an edit — only by somebody answering. Writing
     * those here would make "saved" look like "verified", which is the exact claim this feature must
     * not make.
     */
    fun updateDetails(tx: Tx, contact: EmergencyContact): Int = tx.execute(
        """UPDATE emergency_contacts SET display_name = ?, phone = ?, email = ?, updated_at = ?
           WHERE owner_id = ? AND id = ?""",
        contact.displayName, contact.phone, contact.email, contact.updatedAt,
        UUID.fromString(contact.owner.value), UUID.fromString(contact.id.value)
    )

    /** Verification moves only here, and only with the time that settles it. */
    fun setVerification(tx: Tx, owner: UUID, id: UUID, to: EmergencyContactVerification, at: Instant, now: Instant): Int =
        tx.execute(
            "UPDATE emergency_contacts SET verification = ?, verified_at = ?, updated_at = ? WHERE owner_id = ? AND id = ?",
            to.name, if (to.isSettled) at else null, now, owner, id
        )

    fun delete(tx: Tx, owner: UUID, id: UUID): Int =
        tx.execute("DELETE FROM emergency_contacts WHERE owner_id = ? AND id = ?", owner, id)

    /**
     * Rewrites the owner's order in one transaction.
     *
     * The unique constraint on `(owner_id, position)` is DEFERRABLE INITIALLY DEFERRED precisely so
     * this can move rows through states that briefly collide — swapping two contacts has no valid
     * intermediate without it.
     */
    fun reorder(tx: Tx, owner: UUID, orderedIds: List<UUID>, now: Instant) {
        orderedIds.forEachIndexed { index, id ->
            tx.execute(
                "UPDATE emergency_contacts SET position = ?, updated_at = ? WHERE owner_id = ? AND id = ?",
                index, now, owner, id
            )
        }
    }

    // What happens when a contact's own account is deleted is not here: it is the
    // `accounts_release_emergency_contacts` trigger (V019), so every path that deletes an account gets
    // it. An `unlinkAccount` lived here with no caller, and would have violated V017's reachability
    // CHECK for a contact listed only by account (recovery audit R13).

    // ---- deliveries ---------------------------------------------------------------------------

    /**
     * Records an attempt against an alert. The primary key is `(alert_id, contact_id)`, so the same
     * alert reaching the same contact twice updates one row rather than growing a second.
     */
    fun setDelivery(tx: Tx, alertId: UUID, contactId: UUID, status: DeliveryStatus, reason: String?, now: Instant) {
        tx.execute(
            """INSERT INTO emergency_contact_deliveries (alert_id, contact_id, status, reason, updated_at)
               VALUES (?, ?, ?, ?, ?)
               ON CONFLICT (alert_id, contact_id) DO UPDATE SET
                   status = excluded.status, reason = excluded.reason, updated_at = excluded.updated_at
               WHERE emergency_contact_deliveries.updated_at <= excluded.updated_at""",
            alertId, contactId, status.name, reason, now
        )
    }

    fun deliveriesFor(tx: Tx, alertId: UUID): Map<EmergencyContactId, Pair<DeliveryStatus, String?>> =
        tx.query(
            "SELECT contact_id, status, reason FROM emergency_contact_deliveries WHERE alert_id = ?",
            alertId
        ) {
            EmergencyContactId(it.getObject("contact_id", UUID::class.java).toString()) to
                (DeliveryStatus.valueOf(it.getString("status")) to it.getString("reason"))
        }.toMap()

    /**
     * Whether this alert has already been carried to contacts at all.
     *
     * The escalation's idempotency: a maintenance pass that runs twice, or a process that died
     * between committing the alert and sending, must not tell somebody's mother twice.
     */
    fun hasAnyDelivery(tx: Tx, alertId: UUID): Boolean =
        tx.queryOne("SELECT 1 FROM emergency_contact_deliveries WHERE alert_id = ? LIMIT 1", alertId) { true } ?: false

    private fun ResultSet.toContact(): EmergencyContact {
        val verification = EmergencyContactVerification.valueOf(getString("verification"))
        return EmergencyContact(
            id = EmergencyContactId(getObject("id", UUID::class.java).toString()),
            owner = AccountId(getObject("owner_id", UUID::class.java).toString()),
            account = getObject("account_id", UUID::class.java)?.let { AccountId(it.toString()) },
            displayName = getString("display_name"),
            phone = getString("phone"),
            email = getString("email"),
            position = getInt("position"),
            verification = verification,
            verifiedAt = instantOrNull("verified_at"),
            createdAt = instant("created_at"),
            updatedAt = instant("updated_at")
        )
    }
}
