package com.cirava.app.features.messaging

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingOutcome
import com.cirava.app.domain.messaging.MessagingPreferences
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.service.MessagingService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Instant
import javax.inject.Inject

/**
 * Drives the messaging screens from re-evaluated reads: every write bumps the store's
 * revision, every read goes through the service (reconciliation, authorization, the
 * interval), and the detail screen reports what is on screen so a message for it is
 * never also a notification. A one-minute ticker keeps relative times honest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MessagingViewModel @Inject constructor(
    identity: IdentityRepository,
    private val repository: MessagingRepository,
    private val service: MessagingService,
    private val circles: CircleRepository,
    private val clock: Clock
) : ViewModel(), MessagingHost {

    private val subject: StateFlow<AccountId?> = identity.sessionState
        .map { (it as? SessionState.Authenticated)?.session?.accountId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val visibleScreens = MutableStateFlow(0)
    private val ticker = visibleScreens.flatMapLatest { count ->
        if (count <= 0) flowOf(clock.instant())
        else flow { while (true) { emit(clock.instant()); delay(TICK_MILLIS) } }
    }

    private val selected = MutableStateFlow<ConversationId?>(null)

    override val conversations: StateFlow<ConversationsState> =
        combine(subject, repository.status, repository.revision, ticker) { me, status, _, _ -> me to status }
            .mapLatest { (me, status) ->
                when {
                    me == null -> ConversationsState.NoSession
                    status == MessagingStoreStatus.Loading || status == MessagingStoreStatus.NoOwner -> ConversationsState.Loading
                    status != MessagingStoreStatus.Ready -> ConversationsState.Unavailable(status)
                    else -> ConversationsState.Content(me, service.conversationsFor(me))
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConversationsState.Loading)

    override val detail: StateFlow<ConversationDetailState> =
        combine(subject, repository.status, repository.revision, selected, ticker) { me, status, _, id, _ -> Triple(me, status, id) }
            .mapLatest { (me, status, id) ->
                when {
                    me == null || id == null -> ConversationDetailState.Unavailable
                    status == MessagingStoreStatus.Loading || status == MessagingStoreStatus.NoOwner -> ConversationDetailState.Loading
                    status != MessagingStoreStatus.Ready -> ConversationDetailState.Unavailable
                    else -> service.conversation(me, id)?.let { ConversationDetailState.Content(me, it) } ?: ConversationDetailState.Unavailable
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConversationDetailState.Loading)

    override val newConversation: StateFlow<NewConversationState> =
        combine(subject, repository.status, repository.revision) { me, status, _ -> me to status }
            .flatMapLatest { (me, status) ->
                if (me == null || status != MessagingStoreStatus.Ready) flowOf(NewConversationState(emptyList(), emptyList(), emptyMap()))
                else circles.observeCirclesFor(me).mapLatest { list ->
                    val now = clock.instant()
                    val index = runCatching { repository.getIndex() }.getOrNull()
                    val options = list.filter { CircleLifecyclePolicy.isActive(it, now) && circles.getMembership(it.id, me)?.state == MembershipState.Active }
                        .map { CircleConversationOption(it, index?.circleIndex?.get(it.id)) }
                    NewConversationState(options, service.directCandidates(me), index?.labels?.associateBy { it.accountId } ?: emptyMap())
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NewConversationState(emptyList(), emptyList(), emptyMap()))

    override val settings: StateFlow<MessagingSettingsState> =
        combine(repository.status, repository.revision) { status, _ -> status }
            .map { status -> MessagingSettingsState(if (status == MessagingStoreStatus.Ready) runCatching { repository.getIndex().preferences }.getOrDefault(MessagingPreferences.Default) else MessagingPreferences.Default) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MessagingSettingsState(MessagingPreferences.Default))

    private val messageFlow = MutableStateFlow<MessagingMessage?>(null)
    override val message: StateFlow<MessagingMessage?> = messageFlow.asStateFlow()

    private val openedFlow = MutableStateFlow<ConversationId?>(null)
    override val opened: StateFlow<ConversationId?> = openedFlow.asStateFlow()
    override fun consumeOpened() { openedFlow.value = null }

    override val remoteConnected: Boolean get() = service.syncsWithServer

    override fun now(): Instant = clock.instant()
    override fun screenStarted() {
        visibleScreens.value += 1
        // Opening Messages asks the server what changed: the realtime nudge only fires while
        // somebody is sending, so a phone that was offline, or signed in fresh, would otherwise wait
        // for the next message to see the ones it missed.
        if (visibleScreens.value == 1) viewModelScope.launch { repeat(PULL_PAGES) { if (service.pull() == 0) return@launch } }
    }
    override fun screenStopped() { visibleScreens.value = (visibleScreens.value - 1).coerceAtLeast(0) }

    override fun select(id: ConversationId?) {
        selected.value = id
        service.setOpenConversation(id)
    }

    override fun openCircleConversation(circleId: CircleId) = act { me ->
        service.openCircleConversation(me, circleId).report { c -> openedFlow.value = c.id; null }
    }

    override fun startDirect(other: AccountId) = act { me ->
        service.startDirect(me, other).report { c -> openedFlow.value = c.id; null }
    }

    /** A send's outcome is shown on the message row itself; only a refusal becomes a snackbar. */
    override fun send(id: ConversationId, text: String) = act { me -> service.send(me, id, text).report { null } }

    override fun retry(id: ConversationId, messageId: MessageId) = act { me -> service.retry(me, id, messageId).report { null } }
    override fun edit(id: ConversationId, messageId: MessageId, text: String) = act { me -> service.edit(me, id, messageId, text).report { null } }
    override fun deleteForMe(id: ConversationId, messageId: MessageId) = act { me -> service.deleteForMe(me, id, messageId).report { null } }
    override fun deleteForEveryone(id: ConversationId, messageId: MessageId) = act { me ->
        service.deleteForEveryone(me, id, messageId).report { MessagingCopy.DELETE_FOR_EVERYONE_NOTE }
    }
    override fun react(id: ConversationId, messageId: MessageId, emoji: String?) = act { me -> service.react(me, id, messageId, emoji).report { null } }
    override fun markRead(id: ConversationId, upToSequence: Long) = act { me -> service.markRead(me, id, upToSequence).report { null } }
    override fun saveDraft(id: ConversationId, text: String) = act { me -> service.saveDraft(me, id, text).report { null } }

    override fun setPinned(id: ConversationId, pinned: Boolean) = act { me -> service.setOrganization(me, id) { it.copy(pinned = pinned) }.report { null } }
    override fun setMuted(id: ConversationId, muted: Boolean) = act { me -> service.setOrganization(me, id) { it.copy(muted = muted) }.report { null } }
    override fun setArchived(id: ConversationId, archived: Boolean) = act { me -> service.setOrganization(me, id) { it.copy(archived = archived) }.report { null } }
    override fun leave(id: ConversationId) = act { me -> service.leave(me, id).report { res(R.string.messaging_vm_left_conversation) } }

    override fun setLabel(account: AccountId, label: String) = act { me -> service.setLabel(me, account, label).report { null } }
    override fun setShareReadReceipts(enabled: Boolean) = act { me -> service.setPreferences(me) { it.copy(shareReadReceipts = enabled) }.report { null } }

    override fun resetStore() {
        viewModelScope.launch {
            repository.reset()
            messageFlow.value = MessagingMessage.Success(res(R.string.messaging_vm_store_cleared))
        }
    }

    override fun clearMessage() { messageFlow.value = null }

    private fun act(block: suspend (AccountId) -> Unit) {
        val me = subject.value ?: run { messageFlow.value = MessagingMessage.Failure(res(R.string.messaging_vm_sign_in_first)); return }
        viewModelScope.launch { block(me) }
    }

    private fun <T> MessagingOutcome<T>.report(success: (T) -> UiText?) {
        when (this) {
            is MessagingOutcome.Ok -> success(value)?.let { messageFlow.value = MessagingMessage.Success(it) }
            is MessagingOutcome.Err -> messageFlow.value = MessagingMessage.Failure(MessagingCopy.error(error))
        }
    }

    private companion object {
        /** Pages fetched when Messages opens; a cursor that still reports more is fetched on the next open or frame. */
        const val PULL_PAGES = 5
        const val TICK_MILLIS = 60_000L
    }
}
