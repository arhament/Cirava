package com.cirava.app.features.messaging

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingPreferences
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.service.ConversationView
import com.cirava.app.domain.messaging.service.ConversationsView
import com.cirava.app.domain.messaging.service.DirectCandidate
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

sealed interface ConversationsState {
    data object NoSession : ConversationsState
    data object Loading : ConversationsState

    /** The store cannot be trusted; nothing is shown from it until it is reset. */
    data class Unavailable(val status: MessagingStoreStatus) : ConversationsState

    data class Content(val me: AccountId, val view: ConversationsView) : ConversationsState
}

sealed interface ConversationDetailState {
    data object Loading : ConversationDetailState

    /** Does not exist, or may no longer be seen by this person. Nothing from it is shown. */
    data object Unavailable : ConversationDetailState

    data class Content(val me: AccountId, val view: ConversationView) : ConversationDetailState
}

/** A circle whose conversation the person may open (created on first use). */
data class CircleConversationOption(val circle: Circle, val existing: ConversationId?)

data class NewConversationState(
    val circles: List<CircleConversationOption>,
    val people: List<DirectCandidate>,
    val labels: Map<AccountId, PersonLabel>
)

data class MessagingSettingsState(val preferences: MessagingPreferences)

sealed interface MessagingMessage {
    data class Success(val text: UiText) : MessagingMessage
    data class Failure(val text: UiText) : MessagingMessage
}

/**
 * What the messaging screens need from whoever drives them. `MessagingViewModel` is the
 * production implementation; the navigation host depends only on this.
 */
interface MessagingHost {
    val conversations: StateFlow<ConversationsState>
    val detail: StateFlow<ConversationDetailState>
    val newConversation: StateFlow<NewConversationState>
    val settings: StateFlow<MessagingSettingsState>
    val message: StateFlow<MessagingMessage?>

    /** A conversation just opened or created that the host should navigate to, consumed once. */
    val opened: StateFlow<ConversationId?>
    fun consumeOpened()

    /** True only when a real backend gateway is bound. Never on this build. */
    val remoteConnected: Boolean

    fun now(): Instant
    fun screenStarted()
    fun screenStopped()

    /** The conversation on screen, or none. Drives the detail state and notification suppression. */
    fun select(id: ConversationId?)

    fun openCircleConversation(circleId: CircleId)
    fun startDirect(other: AccountId)

    fun send(id: ConversationId, text: String)
    fun retry(id: ConversationId, messageId: MessageId)
    fun edit(id: ConversationId, messageId: MessageId, text: String)
    fun deleteForMe(id: ConversationId, messageId: MessageId)
    fun deleteForEveryone(id: ConversationId, messageId: MessageId)
    fun react(id: ConversationId, messageId: MessageId, emoji: String?)
    fun markRead(id: ConversationId, upToSequence: Long)
    fun saveDraft(id: ConversationId, text: String)

    fun setPinned(id: ConversationId, pinned: Boolean)
    fun setMuted(id: ConversationId, muted: Boolean)
    fun setArchived(id: ConversationId, archived: Boolean)
    fun leave(id: ConversationId)

    fun setLabel(account: AccountId, label: String)
    fun setShareReadReceipts(enabled: Boolean)

    fun resetStore()
    fun clearMessage()
}
