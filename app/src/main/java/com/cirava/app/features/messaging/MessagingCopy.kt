package com.cirava.app.features.messaging

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.FailureReason
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessagingError
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.service.ConversationSummary
import com.cirava.app.features.circles.CircleCopy
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Every sentence the messaging screens say. Truthful about the missing backend, never
 * "sent" for a message that only this phone holds, never a name the platform does not
 * have (docs/adr/0030).
 */
object MessagingCopy {
    const val SYNC_LIMITATION = "Messages stay on this device until messaging sync is available."
    const val WAITING = "Waiting to send"
    const val FAILED = "Couldn't send"
    const val DELIVERED = "Delivered"
    const val SENT = "Sent"
    const val DELETED = "Message removed"
    const val EDITED = "Edited"
    const val NEW_MESSAGES = "New messages"
    const val EMPTY_LIST_TITLE = "No conversations yet"
    const val EMPTY_LIST_BODY = "Message a circle, or someone you share one with. Everything you write stays private to the people in the conversation."
    const val EMPTY_DETAIL = "Nothing here yet. Say something."
    const val UNAVAILABLE_TITLE = "This conversation isn't available to you any more"
    const val UNAVAILABLE_BODY = "You may have left the circle it belongs to, or been removed from it. Nothing from it is shown."
    const val CLOSED = "This conversation has ended. You can still read it, but nothing more can be sent."
    const val STORE_UNAVAILABLE_TITLE = "Messages can't be read"
    const val STORE_UNAVAILABLE_BODY = "The stored conversations on this phone failed their integrity check. Nothing from them is shown. You can clear them and start again."
    const val PRIVATE_LIMITATION = "Only the people in this conversation can see it. Phone-use, location, safety and driving state never appear here."
    const val READ_RECEIPTS_TITLE = "Share read receipts"
    const val READ_RECEIPTS_BODY = "When on, the people you talk to can see that you've read their messages — once messaging sync is available. Off, nobody is told."
    const val DELETE_FOR_EVERYONE_NOTE = "Removed here now. Other phones will be told when messaging sync is available."

    /** The person's own short time, in their locale and zone. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant.atZone(zone))

    /** "Today", "Yesterday", or the person's own short date. */
    fun day(instant: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String {
        val date = instant.atZone(zone).toLocalDate()
        val today = now.atZone(zone).toLocalDate()
        return when (date) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(date)
        }
    }

    fun dayOf(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): LocalDate = instant.atZone(zone).toLocalDate()

    /** For the list: time today, the day otherwise. */
    fun relative(instant: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        val age = Duration.between(instant, now)
        return when {
            age.isNegative || age < Duration.ofMinutes(1) -> "Now"
            dayOf(instant, zone) == dayOf(now, zone) -> time(instant, zone)
            else -> day(instant, now, zone)
        }
    }

    /** How a person is shown: "You", the label the owner chose, or a short form of their identifier. */
    fun person(account: AccountId, me: AccountId, labels: Map<AccountId, PersonLabel>): String =
        if (account == me) "You" else com.cirava.app.domain.identity.PersonNames.of(account, labels[account]?.label)

    fun title(summary: ConversationSummary, me: AccountId, labels: Map<AccountId, PersonLabel>): String =
        summary.circleName ?: summary.other?.let { person(it, me, labels) } ?: "Conversation"

    fun delivery(message: Message): String? = when (val d = message.delivery) {
        DeliveryState.LocalPending, DeliveryState.AwaitingRemote -> WAITING
        is DeliveryState.Sent -> SENT
        is DeliveryState.Delivered -> DELIVERED
        is DeliveryState.Failed -> "$FAILED · ${failure(d.reason)}"
    }

    fun failure(reason: FailureReason): String = when (reason) {
        FailureReason.NoRemote -> "no messaging sync yet"
        FailureReason.Unauthorized -> "you can't send here any more"
        FailureReason.Rejected -> "it was refused"
        FailureReason.RateLimited -> "too many messages, try again shortly"
        FailureReason.ConversationUnavailable -> "the conversation isn't available"
        FailureReason.Unavailable -> "messaging couldn't be reached"
    }

    /** A one-line preview for the list. Never the body of a removed message. */
    fun preview(message: Message?, me: AccountId, labels: Map<AccountId, PersonLabel>, direct: Boolean): String {
        if (message == null) return "No messages yet"
        val body = if (message.isDeleted) DELETED else message.body.lineSequence().first().let { if (it.length > 80) it.take(79) + "…" else it }
        val prefix = if (message.senderId == me) "You: " else if (direct) "" else "${person(message.senderId, me, labels)}: "
        val state = if (message.senderId == me && !message.delivery.isSettled && !message.isDeleted) " · ${WAITING.lowercase()}" else ""
        return "$prefix$body$state"
    }

    fun unread(count: Int): String = if (count == 1) "1 unread message" else "$count unread messages"

    fun error(error: MessagingError): String = when (error) {
        MessagingError.ConversationNotFound -> "That conversation no longer exists."
        MessagingError.MessageNotFound -> "That message is no longer here."
        MessagingError.ConversationClosed -> "This conversation has ended."
        MessagingError.NoSharedCircle -> "You can only message people you share an active circle with."
        is MessagingError.InvalidBody -> when (val r = error.result) {
            MessagePolicy.Result.Blank -> "Write something first."
            is MessagePolicy.Result.TooLong -> "That's too long — ${r.max} characters at most."
            is MessagePolicy.Result.Valid -> "That message can't be sent."
        }
        is MessagingError.Denied -> "You can't do that: ${CircleCopy.denial(error.reason)}."
        MessagingError.StorageUnavailable -> "Messages can't be saved on this phone right now."
        MessagingError.NotSignedIn -> "Sign in first."
        MessagingError.NothingToRetry -> "There's nothing to retry."
        MessagingError.RetriesExhausted -> "That message couldn't be sent after several tries."
        // Says what is true and what to do, rather than "something went wrong". Opening a
        // conversation needs the network because only the server can name a new one; a conversation
        // already open keeps accepting messages offline, so this never appears for one of those.
        MessagingError.ConversationUnavailableOffline -> "A new conversation needs a connection. Messages in conversations you've already opened will still send when you're back."
    }
}
