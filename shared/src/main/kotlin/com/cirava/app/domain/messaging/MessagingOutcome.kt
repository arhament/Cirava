package com.cirava.app.domain.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.DenialReason
import java.time.Instant

/** The audit stream: identifiers only. Never a body. */
sealed interface MessagingEvent {
    val at: Instant

    data class ConversationCreated(val conversation: Conversation, val by: AccountId, override val at: Instant) : MessagingEvent
    data class MessageSent(val conversationId: ConversationId, val messageId: MessageId, val sender: AccountId, override val at: Instant) : MessagingEvent

    /** A message from someone else reached this phone through the backend. The only producer is remote ingestion. */
    data class MessageReceived(val conversationId: ConversationId, val messageId: MessageId, val sender: AccountId, override val at: Instant) : MessagingEvent
    data class ParticipantLeft(val conversationId: ConversationId, val account: AccountId, override val at: Instant) : MessagingEvent
    data class ParticipantRemoved(val conversationId: ConversationId, val account: AccountId, override val at: Instant) : MessagingEvent
}

sealed interface MessagingError {
    data object ConversationNotFound : MessagingError
    data object MessageNotFound : MessagingError
    data object ConversationClosed : MessagingError
    data object NoSharedCircle : MessagingError
    data class InvalidBody(val result: MessagePolicy.Result) : MessagingError
    data class Denied(val reason: DenialReason) : MessagingError
    data object StorageUnavailable : MessagingError
    data object NotSignedIn : MessagingError
    data object NothingToRetry : MessagingError
    data object RetriesExhausted : MessagingError

    /**
     * A conversation that does not exist yet cannot be opened without the server, because the server
     * is what names it. Distinct from [StorageUnavailable]: nothing is wrong, and the same action
     * will succeed when there is a route. An already-open conversation is not affected — messages
     * into one still queue offline, which is what the offline gate proves.
     */
    data object ConversationUnavailableOffline : MessagingError
}

sealed interface MessagingOutcome<out T> {
    data class Ok<T>(val value: T) : MessagingOutcome<T>
    data class Err(val error: MessagingError) : MessagingOutcome<Nothing>

    val isOk: Boolean get() = this is Ok
}

fun <T> MessagingOutcome<T>.getOrNull(): T? = (this as? MessagingOutcome.Ok)?.value
fun <T> MessagingOutcome<T>.errorOrNull(): MessagingError? = (this as? MessagingOutcome.Err)?.error

/**
 * What a send *did* — never what it will do. On this build every accepted send ends at
 * [AwaitingRemote]; [Sent] exists for the day a gateway answers (docs/adr/0030).
 */
sealed interface SendResult {
    data class AwaitingRemote(val message: Message) : SendResult
    data class Sent(val message: Message) : SendResult
    data class Failed(val message: Message, val reason: FailureReason) : SendResult
}

/** Bounded, explicit, foreground-only retry. INITIAL DEFAULTS. */
data class RetryPolicy(val maxAttempts: Int = 5) {
    init {
        require(maxAttempts >= 1)
    }

    fun canRetry(retryCount: Int, delivery: DeliveryState): Boolean =
        retryCount < maxAttempts && (delivery is DeliveryState.AwaitingRemote || (delivery is DeliveryState.Failed && delivery.retryable))

    companion object {
        val InitialDefaults = RetryPolicy()
    }
}

/** A circle conversation exists per circle; the lookup is an index, the id is the identity. */
data class CircleConversationRef(val circleId: CircleId, val conversationId: ConversationId)
