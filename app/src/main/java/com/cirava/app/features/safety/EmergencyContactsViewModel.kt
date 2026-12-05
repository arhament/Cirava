package com.cirava.app.features.safety

import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.safety.ContactAlert
import com.cirava.app.domain.safety.ContactsResult
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactsGateway
import com.cirava.app.domain.safety.IncomingContactRequest
import com.cirava.contract.v1.PushKeys
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import java.util.UUID
import javax.inject.Inject

/** Somebody in one of my circles who could be linked to a contact, so the server can ask them to confirm. */
data class LinkableMember(val account: AccountId, val label: String)

/** A request to be somebody's emergency contact, with the best honest name this phone has for them. */
data class RequestRow(val request: IncomingContactRequest, val askedBy: UiText)

/** An alert that reached me as somebody's emergency contact (R9), named the same honest way. */
data class ContactAlertRow(val alert: ContactAlert, val from: UiText)

sealed interface EmergencyContactsState {
    /** This build has no backend. Contacts are escalated by the server, so there is nothing to manage. */
    data object NoBackend : EmergencyContactsState
    data object Loading : EmergencyContactsState

    /** The server could not be asked and nothing has been read yet. Never shown as an empty list. */
    data object Unreachable : EmergencyContactsState

    data class Content(
        val contacts: List<EmergencyContact>,
        val smsAvailable: Boolean,
        /** Contacts without Cirava but with an address are emailed (5 Dec 2026). */
        val emailAvailable: Boolean = false,
        /** Contacts whose address asked not to be emailed; they are reached no other way unless texted. */
        val emailStopped: Set<EmergencyContactId> = emptySet(),
        val requests: List<RequestRow>,
        val linkable: List<LinkableMember>,
        /** Alerts that reached me as somebody's contact, open first. */
        val alertsForMe: List<ContactAlertRow> = emptyList(),
        /** The last refresh failed; what is shown is the last answer the server gave. */
        val stale: Boolean = false
    ) : EmergencyContactsState
}

/**
 * The emergency-contact list and the requests waiting for this person (recovery audit R5, R10).
 *
 * Every change goes to the server and the screen shows the server's answer — never an optimistic
 * row. A contact the phone believes exists but the server does not would be the worst kind of
 * safety screen: one that reassures about somebody who will not be told.
 */
@HiltViewModel
class EmergencyContactsViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val circles: CircleRepository,
    gateway: Optional<EmergencyContactsGateway>,
    push: RemotePushDelivery
) : ViewModel() {
    private val gateway: EmergencyContactsGateway? = gateway.orElse(null)
    private val mutableState = MutableStateFlow<EmergencyContactsState>(
        if (this.gateway == null) EmergencyContactsState.NoBackend else EmergencyContactsState.Loading
    )
    val state: StateFlow<EmergencyContactsState> = mutableState.asStateFlow()

    private val messageFlow = MutableStateFlow<SafetyMessage?>(null)
    val message: StateFlow<SafetyMessage?> = messageFlow.asStateFlow()

    private val one = Mutex()

    init {
        if (this.gateway != null) {
            refresh()
            // A request arriving while the screen is open shows without leaving it.
            viewModelScope.launch {
                push.wakeUps.collect { if (it.targetType == PushKeys.TARGET_CONTACT_REQUEST || it.targetType == PushKeys.TARGET_CONTACT_ALERT) refresh() }
            }
        }
    }

    fun refresh() {
        val gateway = gateway ?: return
        viewModelScope.launch {
            one.withLock {
                val list = gateway.list()
                val requests = gateway.incomingRequests()
                val alerts = gateway.incomingAlerts()
                val previous = mutableState.value as? EmergencyContactsState.Content
                mutableState.value = when {
                    list is ContactsResult.Ok -> EmergencyContactsState.Content(
                        contacts = list.value.contacts,
                        smsAvailable = list.value.smsAvailable,
                        emailAvailable = list.value.emailAvailable,
                        emailStopped = list.value.emailStopped,
                        requests = (requests as? ContactsResult.Ok)?.value?.let { rows(it) } ?: previous?.requests.orEmpty(),
                        linkable = linkable(list.value.contacts),
                        alertsForMe = (alerts as? ContactsResult.Ok)?.value?.let { alertRows(it) } ?: previous?.alertsForMe.orEmpty(),
                        stale = requests !is ContactsResult.Ok || alerts !is ContactsResult.Ok
                    )
                    previous != null -> previous.copy(stale = true)
                    else -> EmergencyContactsState.Unreachable
                }
            }
        }
    }

    fun add(name: String, phone: String?, email: String?, account: AccountId?) = act(res(R.string.emergency_contacts_vm_saved)) {
        it.add(EmergencyContactId(UUID.randomUUID().toString()), name.trim(), phone.clean(), email.clean(), account)
    }

    fun edit(contact: EmergencyContact, name: String, phone: String?, email: String?) = act(res(R.string.emergency_contacts_vm_updated)) {
        it.edit(contact.id, name.trim(), phone.clean(), email.clean())
    }

    fun remove(contact: EmergencyContact) = act(res(R.string.emergency_contacts_vm_removed, contact.displayName)) { it.remove(contact.id) }

    /** Moves a contact one place earlier or later in the order they are tried. */
    fun move(contact: EmergencyContact, by: Int) {
        val content = mutableState.value as? EmergencyContactsState.Content ?: return
        val order = content.contacts.map { it.id }.toMutableList()
        val from = order.indexOf(contact.id)
        val to = from + by
        if (from < 0 || to !in order.indices) return
        order.add(to, order.removeAt(from))
        act(res(R.string.emergency_contacts_vm_order_saved)) { it.reorder(order) }
    }

    fun requestVerification(contact: EmergencyContact) =
        act(res(R.string.emergency_contacts_vm_asked_to_confirm, contact.displayName)) { it.requestVerification(contact.id) }

    fun answer(row: RequestRow, accept: Boolean) =
        act(if (accept) res(R.string.emergency_contacts_vm_now_listed) else res(R.string.emergency_contacts_vm_declined)) { it.answer(row.request, accept) }

    fun clearMessage() { messageFlow.value = null }

    private fun act(success: UiText, block: suspend (EmergencyContactsGateway) -> ContactsResult<*>) {
        val gateway = gateway ?: return
        viewModelScope.launch {
            messageFlow.value = when (val r = block(gateway)) {
                is ContactsResult.Ok -> SafetyMessage.Success(success)
                is ContactsResult.Refused -> SafetyMessage.Failure(r.message.raw())
                ContactsResult.Unreachable -> SafetyMessage.Failure(res(R.string.emergency_contacts_vm_unreachable))
            }
            refresh()
        }
    }

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    private fun me(): AccountId? = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId

    /** Names come from shared circles because Cirava has no profiles; an id is never shown as a name. */
    private suspend fun sharedCircleNames(other: AccountId): List<String> {
        val me = me() ?: return emptyList()
        return circles.observeCirclesFor(me).first().filter { circle ->
            circles.getMembership(circle.id, other)?.state == MembershipState.Active
        }.map { it.displayName }
    }

    private suspend fun rows(requests: List<IncomingContactRequest>): List<RequestRow> = requests.map { r ->
        val shared = sharedCircleNames(r.owner)
        RequestRow(r, personFrom(r.owner, shared))
    }

    private suspend fun alertRows(alerts: List<ContactAlert>): List<ContactAlertRow> =
        alerts.sortedWith(compareBy<ContactAlert> { it.resolved }.thenByDescending { it.createdAt }).map { a ->
            val shared = sharedCircleNames(a.subject)
            ContactAlertRow(a, personFrom(a.subject, shared))
        }

    /** Who it is, when the server says this person may know it; else where they are known from. */
    private fun personFrom(account: AccountId, sharedCircles: List<String>): UiText {
        val name = com.cirava.app.domain.identity.PersonNames.of(account).takeUnless { com.cirava.app.domain.identity.PersonNames.isUnnamed(it) } ?: return someoneFrom(sharedCircles)
        return if (sharedCircles.isEmpty()) name.raw()
        else res(R.string.emergency_contacts_vm_person_in, name, UiText.Join(sharedCircles.map { it.raw() }, R.string.list_separator_comma))
    }

    private fun someoneFrom(sharedCircles: List<String>): UiText =
        if (sharedCircles.isEmpty()) res(R.string.emergency_contacts_vm_someone_no_shared_circle)
        else res(R.string.emergency_contacts_vm_someone_in, UiText.Join(sharedCircles.map { it.raw() }, R.string.list_separator_comma))

    private suspend fun linkable(existing: List<EmergencyContact>): List<LinkableMember> {
        val me = me() ?: return emptyList()
        val taken = existing.mapNotNull { it.account }.toSet()
        val byAccount = linkedMapOf<AccountId, MutableList<String>>()
        circles.observeCirclesFor(me).first().forEach { circle ->
            circles.getMemberships(circle.id)
                .filter { it.state == MembershipState.Active && it.accountId != me && it.accountId !in taken }
                .forEach { byAccount.getOrPut(it.accountId) { mutableListOf() } += circle.displayName }
        }
        return byAccount.map { (account, names) -> LinkableMember(account, "${com.cirava.app.domain.identity.PersonNames.of(account)} · ${names.joinToString(", ")}") }
    }
}
