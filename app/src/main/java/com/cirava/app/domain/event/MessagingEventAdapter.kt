package com.cirava.app.domain.event

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.service.MessagingService
import java.util.UUID
import javax.inject.Inject

/**
 * Turns a messaging audit event into the event it means for one person, or none.
 *
 * Addressing (docs/adr/0030): the recipient must be able to open the conversation
 * *now* — the same `ViewConversation` decision the screen makes, read at event time
 * — and is never the sender. A message this phone sent addresses nobody here (the
 * other phones learn through the backend); a conversation someone started with the
 * recipient is a quiet line; a participant leaving or being removed tells nobody.
 * Nothing about the body, the sender's identity or the count travels.
 */
class MessagingEventAdapter @Inject constructor(
    private val messaging: MessagingService
) {

    suspend fun forRecipient(event: MessagingEvent, recipient: AccountId): CiravaEvent? {
        val (kind, priority, actor, conversation) = when (event) {
            is MessagingEvent.MessageReceived -> {
                if (event.sender == recipient) return null
                Addressed(EventKind.MessageReceived(event.conversationId, event.messageId), EventPriority.Normal, event.sender, event.conversationId)
            }
            is MessagingEvent.ConversationCreated -> {
                if (event.by == recipient || event.conversation.kind != ConversationKind.Direct) return null
                Addressed(EventKind.ConversationStarted(event.conversation.id), EventPriority.Informational, event.by, event.conversation.id)
            }
            is MessagingEvent.MessageSent, is MessagingEvent.ParticipantLeft, is MessagingEvent.ParticipantRemoved -> return null
        }
        if (!messaging.authorizeView(recipient, conversation).isAllowed) return null
        val circleId = messaging.circleOf(recipient, conversation)
        return CiravaEvent(
            id = EventId(UUID.randomUUID().toString()),
            occurredAt = event.at,
            category = EventCategory.Messaging,
            priority = priority,
            recipient = recipient,
            actor = actor,
            circleId = circleId,
            kind = kind
        )
    }

    private data class Addressed(
        val kind: EventKind,
        val priority: EventPriority,
        val actor: AccountId,
        val conversation: com.cirava.app.domain.messaging.ConversationId
    )
}
