package com.cirava.app.domain.safety

import com.cirava.app.domain.identity.AccountId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The invariants here are product promises, not type hygiene.
 *
 * Each one exists because the alternative is a sentence Cirava would be telling somebody that is not
 * true — that a contact agreed to this, or that there is a way to reach them.
 */
class EmergencyContactTest {

    private val now = Instant.parse("2026-10-17T09:00:00Z")
    private val me = AccountId("acct-me")
    private val sister = AccountId("acct-sister")

    private fun contact(
        account: AccountId? = null,
        name: String = "Mum",
        phone: String? = "07700 900000",
        email: String? = null,
        position: Int = 0,
        verification: EmergencyContactVerification = EmergencyContactVerification.Unverified,
        verifiedAt: Instant? = null
    ) = EmergencyContact(
        id = EmergencyContactId("ec-1"), owner = me, account = account, displayName = name,
        phone = phone, email = email, position = position, verification = verification,
        verifiedAt = verifiedAt, createdAt = now, updatedAt = now
    )

    @Test
    fun `a contact who is not a Cirava user is perfectly valid`() {
        // The people who matter in an emergency are often not users. Requiring an account would
        // exclude exactly who this feature exists for.
        val mum = contact(account = null, phone = "07700 900000")
        assertTrue(mum.isReachable)
        assertEquals(EmergencyContactVerification.Unverified, mum.verification)
    }

    @Test
    fun `a contact nobody can reach is refused`() {
        // A row with a name and nothing else would sit in the list looking like a safety net.
        val failed = runCatching { contact(account = null, phone = null, email = null) }
        assertTrue("a contact has to be reachable somehow", failed.isFailure)
    }

    @Test
    fun `only a Cirava account can be anything but unverified`() {
        // "We will try your sister" and "your sister has agreed to this" are different promises.
        // Somebody written down on a napkin has agreed to nothing, and the model will not pretend.
        val pretending = runCatching {
            contact(account = null, verification = EmergencyContactVerification.Verified, verifiedAt = now)
        }
        assertTrue("an unasked person cannot be Verified", pretending.isFailure)

        val asked = contact(account = sister, verification = EmergencyContactVerification.Verified, verifiedAt = now)
        assertEquals(EmergencyContactVerification.Verified, asked.verification)
    }

    @Test
    fun `a settled verification carries its time, and an unsettled one does not`() {
        assertTrue(runCatching { contact(account = sister, verification = EmergencyContactVerification.Verified, verifiedAt = null) }.isFailure)
        assertTrue(runCatching { contact(account = sister, verification = EmergencyContactVerification.Pending, verifiedAt = now) }.isFailure)
        // Declined is settled too: the owner can see why somebody is not being tried.
        assertTrue(contact(account = sister, verification = EmergencyContactVerification.Declined, verifiedAt = now).verification.isSettled)
        assertFalse(contact(account = sister, verification = EmergencyContactVerification.Pending).verification.isSettled)
    }

    @Test
    fun `a nameless contact is refused`() {
        // A contact nobody can identify in a hurry is not a contact.
        assertTrue(runCatching { contact(name = "  ") }.isFailure)
        assertTrue(runCatching { contact(name = "x".repeat(EmergencyContact.MAX_NAME + 1)) }.isFailure)
    }

    @Test
    fun `the list is bounded`() {
        // Not for the person's sake -- twenty is far more than anybody needs -- but so one account
        // cannot make the escalation fan-out unbounded.
        assertTrue(runCatching { contact(position = EmergencyContact.MAX_CONTACTS) }.isFailure)
        assertTrue(runCatching { contact(position = -1) }.isFailure)
        assertEquals(19, contact(position = 19).position)
    }

    @Test
    fun `a phone number is kept as the owner typed it`() {
        // Normalising numbers across every country Cirava might run in is a reliable way to turn a
        // working number into a broken one, and the one time it matters is the one time nobody is
        // watching to correct it.
        val spaced = contact(phone = "+44 7700 900 000")
        assertEquals("+44 7700 900 000", spaced.phone)
    }
}
