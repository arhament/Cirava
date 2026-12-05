package com.cirava.app.features.safety

import com.cirava.app.data.location.cloud.EmergencyLocationShare
import com.cirava.app.data.safety.ImHereCheckIn
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.circle.Role
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceOccupancy
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.app.testing.en
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The copy and pure rules behind the 5 Dec 2026 safety gaps (`docs/product/cirava-vs-life360.md`): emailing
 * contacts who don't use Cirava, sharing a location when asking for help, and the one-tap "I'm here".
 */
class LifeSafetyGapsTest {
    private val now = Instant.parse("2026-12-05T12:00:00Z")
    private val me = AccountId("acct-me")
    private val circle = CircleId("c-family")

    private fun contact(phone: String? = null, email: String? = null, account: AccountId? = null) =
        EmergencyContact(EmergencyContactId("c-1"), me, account, "Aunt", phone, email, 0, createdAt = now, updatedAt = now)

    // ---- emergency contacts by email ----------------------------------------------------------------

    @Test
    fun `an email-only contact is said to be emailed only when this deployment emails`() {
        val emailOnly = contact(email = "aunt@example.com")
        assertTrue(verificationLine(emailOnly, smsAvailable = false, emailAvailable = true).en().contains("Emailed"))
        assertFalse(verificationLine(emailOnly, smsAvailable = false, emailAvailable = false).en().contains("Emailed"))
    }

    @Test
    fun `a contact who stopped emails is told plainly that they will not be reached`() {
        val line = verificationLine(contact(email = "aunt@example.com"), smsAvailable = false, emailAvailable = true, emailStopped = true).en()
        assertTrue(line, line.contains("not to email"))
        assertFalse(line.contains("Emailed"))
    }

    @Test
    fun `text comes first, as on the server, so a number with texting is texted not emailed`() {
        val both = contact(phone = "07700900001", email = "aunt@example.com")
        assertTrue(verificationLine(both, smsAvailable = true, emailAvailable = true).en().contains("Texted"))
    }

    @Test
    fun `a phone-only contact without texting is pointed at the one thing that would reach them`() {
        val line = verificationLine(contact(phone = "07700900001"), smsAvailable = false, emailAvailable = true).en()
        assertTrue(line, line.contains("Add their email"))
    }

    @Test
    fun `a linked contact's line is about confirming, never about email`() {
        val linked = contact(email = "aunt@example.com", account = AccountId("acct-aunt"))
        assertEquals("Not asked to confirm yet.", verificationLine(linked, smsAvailable = false, emailAvailable = true).en())
        assertEquals(
            "Agreed to be your contact.",
            verificationLine(linked.copy(verification = EmergencyContactVerification.Verified, verifiedAt = now), false, true).en()
        )
    }

    @Test
    fun `the header names only the channels this deployment has`() {
        assertFalse(deliveryHeader(smsAvailable = false, emailAvailable = false).en().contains("emailed"))
        assertTrue(deliveryHeader(smsAvailable = false, emailAvailable = true).en().contains("emailed"))
        assertFalse(deliveryHeader(smsAvailable = false, emailAvailable = true).en().contains("get a text"))
        assertTrue(deliveryHeader(smsAvailable = true, emailAvailable = true).en().contains("an email if they have no number"))
    }

    // ---- "let them see where I am" when asking for help ------------------------------------------------

    private fun member(id: String, state: MembershipState = MembershipState.Active) =
        Membership(circle, AccountId(id), Role.Member, state, now, now)

    @Test
    fun `asking for help shares with every active member except the person asking`() {
        val got = EmergencyLocationShare.recipients(
            listOf(member("acct-me"), member("acct-mum"), member("acct-dad"), member("acct-gone", MembershipState.Left), member("acct-new", MembershipState.Invited), member("acct-mum")),
            me
        )
        assertEquals(listOf(AccountId("acct-mum"), AccountId("acct-dad")), got)
    }

    @Test
    fun `the help message says how many can see the person, and never claims more`() {
        assertTrue(SafetyCopy.helpLocation(EmergencyLocationShare.Outcome(2, 0)).en().isNotBlank())
        val nobody = SafetyCopy.helpLocation(EmergencyLocationShare.Outcome(0, 0)).en()
        val failed = SafetyCopy.helpLocation(EmergencyLocationShare.Outcome(0, 2)).en()
        val partly = SafetyCopy.helpLocation(EmergencyLocationShare.Outcome(1, 1)).en()
        assertTrue(setOf(nobody, failed, partly).size == 3)
        assertTrue(partly, partly.contains("1"))
    }

    // ---- "I'm here" ---------------------------------------------------------------------------------

    private fun place(id: String, name: String, kind: PlaceKind = PlaceKind.Custom) =
        Place(PlaceId(id), me, PlaceScope.Private, name, Coordinate(51.5, -0.1), null, PlaceSource.UserCreated, now, now, kind)

    @Test
    fun `I'm here names a place only when the phone saw itself arrive there`() {
        val home = place("p-home", "Home", PlaceKind.Home)
        val gym = place("p-gym", "Gym")
        assertNull(ImHereCheckIn.placeHere(listOf(home, gym), emptyMap()))
        assertNull(ImHereCheckIn.placeHere(listOf(home, gym), mapOf(home.id to PlaceOccupancy.Outside)))
        assertEquals(gym, ImHereCheckIn.placeHere(listOf(home, gym), mapOf(gym.id to PlaceOccupancy.Inside)))
    }

    @Test
    fun `inside two places at once, Home beats a custom place`() {
        val home = place("p-home", "Home", PlaceKind.Home)
        val garden = place("p-garden", "A garden")
        assertEquals(home, ImHereCheckIn.placeHere(listOf(garden, home), mapOf(home.id to PlaceOccupancy.Inside, garden.id to PlaceOccupancy.Inside)))
    }

    @Test
    fun `the I'm here message is a plain sentence with no coordinate`() {
        assertEquals("I'm at Home.", ImHereCheckIn.message(place("p-home", "Home", PlaceKind.Home)).en())
        assertEquals("I'm here and okay.", ImHereCheckIn.message(null).en())
    }
}
