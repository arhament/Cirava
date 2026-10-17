package com.cirava.app.domain.safety

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class EmergencyContactId(val value: String) {
    init { require(value.isNotBlank()) { "An emergency contact needs an id" } }
}

/**
 * Whether this person has agreed to be somebody's emergency contact.
 *
 * Only a Cirava account can be asked, so only a contact with one can be anything but [Unverified].
 * The product must never present an unverified contact as having accepted: "we will try your sister"
 * and "your sister has agreed to this" are different promises, and only one of them is ours to make.
 */
enum class EmergencyContactVerification {
    /** Written down by the owner. Nobody has asked this person anything. */
    Unverified,

    /** Asked, not yet answered. */
    Pending,

    Verified,

    /** Asked and said no. Kept rather than deleted, so the owner can see why they are not listed. */
    Declined;

    val isSettled: Boolean get() = this == Verified || this == Declined
}

/**
 * Somebody to reach when a circle is not enough.
 *
 * ### This is not a route to emergency services
 *
 * Cirava does not call 999, 112 or 911 and must never imply it did. A product that leaves somebody
 * believing an ambulance is on its way is worse than one that was plain about sending a message to
 * their sister. Everything here describes a person the subject nominated.
 *
 * ### Why a contact need not be a Cirava user
 *
 * [account] is nullable because the people who matter in an emergency are frequently not users: a
 * parent, a neighbour with a key. Requiring an account would exclude exactly the people this exists
 * for. A contact with one can be reached in the app; one without is reached by what the owner wrote.
 */
data class EmergencyContact(
    val id: EmergencyContactId,
    val owner: AccountId,
    val account: AccountId?,
    val displayName: String,
    /** As the owner typed it. Normalising numbers across every country Cirava might run in turns working ones into broken ones. */
    val phone: String?,
    val email: String?,
    /** Place in the order the owner wants them tried. Dense and unique per owner. */
    val position: Int,
    val verification: EmergencyContactVerification = EmergencyContactVerification.Unverified,
    val verifiedAt: Instant? = null,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    init {
        require(displayName.isNotBlank() && displayName.length <= MAX_NAME) { "A contact needs a name somebody would recognise in a hurry" }
        require(phone == null || phone.length in 3..MAX_PHONE) { "Invalid phone" }
        require(email == null || email.length in 3..MAX_EMAIL) { "Invalid email" }
        require(position in 0 until MAX_CONTACTS) { "Position out of range" }
        require(account != null || phone != null || email != null) { "A contact has to be reachable somehow" }
        require(verification.isSettled == (verifiedAt != null)) { "A verification time accompanies a settled verification and nothing else" }
        require(verification == EmergencyContactVerification.Unverified || account != null) { "Only an account can be asked" }
    }

    /** Whether Cirava has any way at all to reach this person right now. */
    val isReachable: Boolean get() = account != null || phone != null || email != null

    companion object {
        const val MAX_NAME = 60
        const val MAX_PHONE = 32
        const val MAX_EMAIL = 254

        /**
         * Twenty, which is far more than anybody needs and few enough that the list stays something
         * a person can read in an emergency. A cap exists mainly so one account cannot make the
         * escalation fan-out unbounded.
         */
        const val MAX_CONTACTS = 20
    }
}
