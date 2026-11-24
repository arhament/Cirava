package com.cirava.app.features.safety

import com.cirava.app.testing.en
import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.CircleKind
import com.cirava.app.domain.circle.getOrNull
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.DeviceId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.Session
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.identity.UnavailableReason
import com.cirava.app.domain.notification.PushState
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.safety.ContactAlert
import com.cirava.app.domain.safety.ContactList
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.ContactsResult
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.app.domain.safety.EmergencyContactsGateway
import com.cirava.app.domain.safety.IncomingContactRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * The emergency-contact screen's state (recovery audit R5, R10): only what the server said is shown,
 * a server that cannot be asked is never an empty list, and a contact is never called "agreed"
 * unless they did.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EmergencyContactsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private val now = Instant.parse("2026-10-28T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct-me")
    private val sara = AccountId("acct-sara")
    private val stranger = AccountId("acct-stranger")

    private class SignedIn(account: AccountId, now: Instant) : IdentityRepository {
        override val sessionState: StateFlow<SessionState> =
            MutableStateFlow(SessionState.Authenticated(Session(account, DeviceId("d"), AuthenticationMethod.Passkey, now, now.plusSeconds(3600))))
        override suspend fun awaitSessionState() = sessionState.value
        override suspend fun startEmailSignIn(email: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun verifyEmailCode(code: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun cancelSignIn() = Unit
        override suspend fun startPasskeySignIn() = com.cirava.app.domain.identity.PasskeyCeremonyStart.NotStarted(AuthAttemptState.Unavailable(UnavailableReason.NoBackend))
        override suspend fun completePasskeySignIn(challengeId: String, credentialJson: String) = AuthAttemptState.Unavailable(UnavailableReason.NoBackend)
        override suspend fun signOut() = Unit
    }

    private class NoPush : RemotePushDelivery {
        override val wakeUps = MutableSharedFlow<PushWakeUp>()
        override val state: StateFlow<PushState> = MutableStateFlow(PushState.Unavailable(com.cirava.app.core.text.UiText.Raw("test")))
        override fun onWakeUp(handler: suspend (PushWakeUp) -> Unit) = Unit
    }

    /** The server: holds the list, can be made unreachable, and records every write. */
    private inner class Server : EmergencyContactsGateway {
        var reachable = true
        val contacts = mutableListOf<EmergencyContact>()
        var requests = listOf<IncomingContactRequest>()
        val reorders = mutableListOf<List<EmergencyContactId>>()
        val answers = mutableListOf<Pair<IncomingContactRequest, Boolean>>()

        private fun <T> answer(value: () -> T): ContactsResult<T> = if (!reachable) ContactsResult.Unreachable else ContactsResult.Ok(value())
        override suspend fun list() = answer { ContactList(contacts.toList(), smsAvailable = false) }
        override suspend fun add(id: EmergencyContactId, displayName: String, phone: String?, email: String?, account: AccountId?) = answer {
            EmergencyContact(id, me, account, displayName, phone, email, contacts.size, createdAt = now, updatedAt = now).also { contacts += it }
        }
        override suspend fun edit(id: EmergencyContactId, displayName: String, phone: String?, email: String?) =
            answer { contacts.first { it.id == id } }
        override suspend fun remove(id: EmergencyContactId) = answer { contacts.removeAll { it.id == id }; Unit }
        override suspend fun reorder(ordered: List<EmergencyContactId>) = answer {
            reorders += ordered
            val byId = contacts.associateBy { it.id }
            contacts.clear(); ordered.forEachIndexed { i, id -> contacts += byId.getValue(id).copy(position = i) }
            ContactList(contacts.toList(), false)
        }
        override suspend fun requestVerification(id: EmergencyContactId) = answer { contacts.first { it.id == id } }
        override suspend fun incomingRequests() = answer { requests }
        override suspend fun answer(request: IncomingContactRequest, accept: Boolean) = answer { answers += request to accept; Unit }
        var alerts = listOf<ContactAlert>()
        override suspend fun incomingAlerts() = answer { alerts }
    }

    private suspend fun circles(): LocalCircleRepository {
        val repo = LocalCircleRepository()
        val authz = CircleAuthorization(repo, clock)
        val c = CircleService(repo, authz, clock).create(me, "Family", CircleKind.Permanent).getOrNull()!!
        val invitations = InvitationService(repo, authz, clock)
        val inv = invitations.create(me, c.id, recipient = sara).getOrNull()!!
        assertTrue(invitations.accept(sara, inv.token).isOk)
        return repo
    }

    private fun contact(name: String, position: Int) =
        EmergencyContact(EmergencyContactId("c-$name"), me, null, name, "0770090000$position", null, position, createdAt = now, updatedAt = now)

    @Test
    fun `a build with no backend says so instead of showing an empty list`() = runTest(dispatcher) {
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.empty(), NoPush())
        advanceUntilIdle()
        assertEquals(EmergencyContactsState.NoBackend, vm.state.value)
    }

    @Test
    fun `a server that cannot be asked is not an empty list`() = runTest(dispatcher) {
        val server = Server().apply { reachable = false }
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()
        assertEquals(EmergencyContactsState.Unreachable, vm.state.value)
    }

    @Test
    fun `a contact appears only once the server has it, never optimistically`() = runTest(dispatcher) {
        val server = Server()
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()

        server.reachable = false
        vm.add("Mum", "07700900000", null, null)
        advanceUntilIdle()
        assertTrue(vm.message.value is SafetyMessage.Failure)
        assertTrue("nothing the server lacks is shown", (vm.state.value as EmergencyContactsState.Content).contacts.isEmpty())

        server.reachable = true
        vm.add("  Mum  ", " 07700900000 ", "  ", null)
        advanceUntilIdle()
        val shown = (vm.state.value as EmergencyContactsState.Content).contacts.single()
        assertEquals("Mum", shown.displayName)
        assertEquals("07700900000", shown.phone)
        assertEquals("a blank channel is no channel", null, shown.email)
    }

    @Test
    fun `moving a contact sends the whole order`() = runTest(dispatcher) {
        val server = Server().apply { contacts += contact("Mum", 0); contacts += contact("Dad", 1) }
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()

        vm.move(server.contacts[1], -1)
        advanceUntilIdle()
        assertEquals(listOf(listOf(EmergencyContactId("c-Dad"), EmergencyContactId("c-Mum"))), server.reorders)
        assertEquals(listOf("Dad", "Mum"), (vm.state.value as EmergencyContactsState.Content).contacts.map { it.displayName })
    }

    @Test
    fun `a request is named by a shared circle, or honestly not named`() = runTest(dispatcher) {
        val server = Server().apply {
            requests = listOf(
                IncomingContactRequest(EmergencyContactId("r1"), sara, now),
                IncomingContactRequest(EmergencyContactId("r2"), stranger, now)
            )
        }
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()

        val rows = (vm.state.value as EmergencyContactsState.Content).requests
        assertEquals("Someone in Family", rows[0].askedBy.en())
        assertEquals("Someone you don't share a circle with", rows[1].askedBy.en())
        assertFalse("an account id is never shown as a name", rows.any { it.askedBy.en().contains("acct-") })

        vm.answer(rows[0], accept = true)
        advanceUntilIdle()
        assertEquals(listOf(rows[0].request to true), server.answers)
    }

    @Test
    fun `circle members can be linked, except ones already listed`() = runTest(dispatcher) {
        val server = Server()
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()
        assertEquals(listOf(sara), (vm.state.value as EmergencyContactsState.Content).linkable.map { it.account })

        vm.add("Sara", null, null, sara)
        advanceUntilIdle()
        assertTrue((vm.state.value as EmergencyContactsState.Content).linkable.isEmpty())
    }

    @Test
    fun `only a contact who agreed is described as having agreed`() {
        val base = contact("Mum", 0)
        val linked = base.copy(account = sara)
        val agreed = "Agreed to be your contact."
        assertFalse(verificationLine(base, false).en().contains("Agreed"))
        assertFalse(verificationLine(linked, false).en().contains("Agreed"))
        assertFalse(verificationLine(linked.copy(verification = EmergencyContactVerification.Pending), false).en().contains("Agreed"))
        assertEquals(agreed, verificationLine(linked.copy(verification = EmergencyContactVerification.Verified, verifiedAt = now), false).en())
    }

    @Test
    fun `a contact is only said to be told when this deployment can tell them`() {
        // Found on the Xiaomi: with no SMS provider the row read "Told about requests for help and
        // missed check-ins" -- a promise to a person in trouble that nothing would keep.
        val byPhone = contact("Mum", 0)
        assertFalse(verificationLine(byPhone, smsAvailable = false).en().contains("Texted"))
        assertTrue(verificationLine(byPhone, smsAvailable = false).en().contains("Not reached"))
        assertTrue(verificationLine(byPhone, smsAvailable = true).en().contains("Texted"))
        val emailOnly = byPhone.copy(phone = null, email = "mum@example.com")
        assertFalse("an SMS provider cannot text somebody with no number", verificationLine(emailOnly, smsAvailable = true).en().contains("Texted"))
    }

    @Test
    fun `alerts that reached me as a contact are listed open first and named honestly`() = runTest(dispatcher) {
        val server = Server().apply {
            alerts = listOf(
                ContactAlert(SafetyAlertId("old"), sara, reason = com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested, createdAt = now.minusSeconds(3600), resolved = true),
                ContactAlert(SafetyAlertId("open"), stranger, reason = com.cirava.app.domain.safety.SafetyAlertReason.MissedCheckIn, createdAt = now.minusSeconds(60), resolved = false)
            )
        }
        val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
        advanceUntilIdle()

        val rows = (vm.state.value as EmergencyContactsState.Content).alertsForMe
        assertEquals(listOf("open", "old"), rows.map { it.alert.alertId.value })
        assertEquals("Someone you don't share a circle with", rows[0].from.en())
        assertEquals("Someone in Family", rows[1].from.en())
    }

    @Test
    fun `a contact alert is an urgent safety event with no circle, and passes the event's own rules`() {
        val alert = ContactAlert(SafetyAlertId("a1"), sara, reason = com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested, createdAt = now, resolved = false)
        // CiravaEvent's init enforces category/kind/priority/circle rules; constructing it is the test.
        val event = com.cirava.app.data.safety.ContactAlertSync.eventFor(alert, me)
        assertEquals(com.cirava.app.domain.event.EventPriority.Urgent, event.priority)
        assertEquals(null, event.circleId)
        val shown = com.cirava.app.domain.notification.NotificationTemplates.render(event, circleName = null, groupKey = null)
        assertEquals(com.cirava.app.domain.notification.NotificationTarget.OpenEmergencyContacts, shown.target)
        assertFalse("never names a circle the contact cannot open", shown.text.en().contains("a circle"))
        assertFalse("never claims emergency services", shown.text.en().contains("emergency services were"))
    }

    @Test
    fun `somebody whose name is known is named, in a shared circle or not`() = runTest(dispatcher) {
        val server = Server().apply {
            requests = listOf(IncomingContactRequest(EmergencyContactId("r1"), sara, now), IncomingContactRequest(EmergencyContactId("r2"), stranger, now))
        }
        com.cirava.app.domain.identity.PersonNames.directory = mapOf(sara to "Sara", stranger to "Hamid")
        try {
            val vm = EmergencyContactsViewModel(SignedIn(me, now), circles(), Optional.of(server), NoPush())
            advanceUntilIdle()
            assertEquals(listOf("Sara in Family", "Hamid"), (vm.state.value as EmergencyContactsState.Content).requests.map { it.askedBy.en() })
        } finally { com.cirava.app.domain.identity.PersonNames.directory = emptyMap() }
    }

    @Test
    fun `an alert this phone announced is announced as over, once, and one it never announced is not`() {
        val told = HashSet<String>()
        val announced = object : com.cirava.app.data.safety.AnnouncedContactAlerts {
            override fun contains(alertId: String) = alertId in told
            override fun add(alertId: String) { told += alertId }
            override fun clear() = told.clear()
        }
        val sync = com.cirava.app.data.safety.ContactAlertSync
        fun alert(id: String, resolved: Boolean) = ContactAlert(SafetyAlertId(id), sara, reason = com.cirava.app.domain.safety.SafetyAlertReason.HelpRequested, createdAt = now, resolved = resolved)
        announced.add("told"); announced.add("open")
        val all = listOf(alert("told", true), alert("open", false), alert("unseen", true))
        assertEquals(listOf("told"), sync.over(all, announced).map { it.alertId.value })
        announced.add(sync.resolvedKey(all[0]))
        assertTrue(sync.over(all, announced).isEmpty())
        // The event's own rules accept it: no circle, not urgent.
        val event = sync.resolvedEventFor(all[0], me)
        val shown = com.cirava.app.domain.notification.NotificationTemplates.render(event, circleName = null, groupKey = null)
        assertEquals("Someone who listed you is okay", shown.title.en())
        assertEquals(com.cirava.app.domain.notification.NotificationTarget.OpenEmergencyContacts, shown.target)
    }
}
