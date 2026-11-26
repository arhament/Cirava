package com.cirava.app.features.messaging

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.raw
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
    val SYNC_LIMITATION: UiText = res(R.string.messaging_copy_sync_limitation)
    val WAITING: UiText = res(R.string.messaging_copy_waiting)
    val FAILED: UiText = res(R.string.messaging_copy_failed)
    val DELIVERED: UiText = res(R.string.messaging_copy_delivered)
    val SENT: UiText = res(R.string.messaging_copy_sent)
    val DELETED: UiText = res(R.string.messaging_copy_deleted)
    val EDITED: UiText = res(R.string.messaging_copy_edited)
    val NEW_MESSAGES: UiText = res(R.string.messaging_copy_new_messages)
    val EMPTY_LIST_TITLE: UiText = res(R.string.messaging_copy_empty_list_title)
    val EMPTY_LIST_BODY: UiText = res(R.string.messaging_copy_empty_list_body)
    val EMPTY_DETAIL: UiText = res(R.string.messaging_copy_empty_detail)
    val UNAVAILABLE_TITLE: UiText = res(R.string.messaging_copy_unavailable_title)
    val UNAVAILABLE_BODY: UiText = res(R.string.messaging_copy_unavailable_body)
    val CLOSED: UiText = res(R.string.messaging_copy_closed)
    val STORE_UNAVAILABLE_TITLE: UiText = res(R.string.messaging_copy_store_unavailable_title)
    val STORE_UNAVAILABLE_BODY: UiText = res(R.string.messaging_copy_store_unavailable_body)
    val PRIVATE_LIMITATION: UiText = res(R.string.messaging_copy_private_limitation)
    val READ_RECEIPTS_TITLE: UiText = res(R.string.messaging_copy_read_receipts_title)
    val READ_RECEIPTS_BODY: UiText = res(R.string.messaging_copy_read_receipts_body)
    val READ_RECEIPTS_BODY_SYNCED: UiText = res(R.string.messaging_copy_read_receipts_body_synced)
    val DELETE_FOR_EVERYONE_NOTE: UiText = res(R.string.messaging_copy_delete_for_everyone_note)

    /** The person's own short time, in their locale and zone. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        com.cirava.app.core.design.component.PhoneClock.shortTime().withLocale(locale).format(instant.atZone(zone))

    /** "Today", "Yesterday", or the person's own short date. */
    fun day(instant: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): UiText {
        val date = instant.atZone(zone).toLocalDate()
        val today = now.atZone(zone).toLocalDate()
        return when (date) {
            today -> res(R.string.messaging_copy_today)
            today.minusDays(1) -> res(R.string.messaging_copy_yesterday)
            else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(date).raw()
        }
    }

    fun dayOf(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): LocalDate = instant.atZone(zone).toLocalDate()

    /** For the list: time today, the day otherwise. */
    fun relative(instant: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): UiText {
        val age = Duration.between(instant, now)
        return when {
            age.isNegative || age < Duration.ofMinutes(1) -> res(R.string.messaging_copy_now)
            dayOf(instant, zone) == dayOf(now, zone) -> time(instant, zone).raw()
            else -> day(instant, now, zone)
        }
    }

    /** How a person is shown: "You", the label the owner chose, or a short form of their identifier. */
    fun person(account: AccountId, me: AccountId, labels: Map<AccountId, PersonLabel>): UiText =
        if (account == me) res(R.string.messaging_copy_you) else com.cirava.app.domain.identity.PersonNames.of(account, labels[account]?.label).raw()

    fun title(summary: ConversationSummary, me: AccountId, labels: Map<AccountId, PersonLabel>): UiText =
        summary.circleName?.raw() ?: summary.other?.let { person(it, me, labels) } ?: res(R.string.messaging_copy_conversation)

    fun delivery(message: Message): UiText? = when (val d = message.delivery) {
        DeliveryState.LocalPending, DeliveryState.AwaitingRemote -> WAITING
        is DeliveryState.Sent -> SENT
        is DeliveryState.Delivered -> DELIVERED
        is DeliveryState.Failed -> res(R.string.messaging_copy_failed_because, failure(d.reason))
    }

    fun failure(reason: FailureReason): UiText = when (reason) {
        FailureReason.NoRemote -> res(R.string.messaging_copy_failure_no_remote)
        FailureReason.Unauthorized -> res(R.string.messaging_copy_failure_unauthorized)
        FailureReason.Rejected -> res(R.string.messaging_copy_failure_rejected)
        FailureReason.RateLimited -> res(R.string.messaging_copy_failure_rate_limited)
        FailureReason.ConversationUnavailable -> res(R.string.messaging_copy_failure_conversation_unavailable)
        FailureReason.Unavailable -> res(R.string.messaging_copy_failure_unavailable)
    }

    /** A one-line preview for the list. Never the body of a removed message. */
    fun preview(message: Message?, me: AccountId, labels: Map<AccountId, PersonLabel>, direct: Boolean): UiText {
        if (message == null) return res(R.string.messaging_copy_no_messages_yet)
        val body: UiText = if (message.isDeleted) DELETED else message.body.lineSequence().first().let { if (it.length > 80) it.take(79) + "…" else it }.raw()
        return when {
            message.senderId == me && !message.delivery.isSettled && !message.isDeleted -> res(R.string.messaging_copy_preview_mine_waiting, body)
            message.senderId == me -> res(R.string.messaging_copy_preview_mine, body)
            direct -> body
            else -> res(R.string.messaging_copy_preview_theirs, person(message.senderId, me, labels), body)
        }
    }

    fun unread(count: Int): UiText = plural(R.plurals.messaging_copy_unread_messages, count, count)

    fun error(error: MessagingError): UiText = when (error) {
        MessagingError.ConversationNotFound -> res(R.string.messaging_copy_error_conversation_not_found)
        MessagingError.MessageNotFound -> res(R.string.messaging_copy_error_message_not_found)
        MessagingError.ConversationClosed -> res(R.string.messaging_copy_error_conversation_closed)
        MessagingError.NoSharedCircle -> res(R.string.messaging_copy_error_no_shared_circle)
        is MessagingError.InvalidBody -> when (val r = error.result) {
            MessagePolicy.Result.Blank -> res(R.string.messaging_copy_error_blank)
            is MessagePolicy.Result.TooLong -> plural(R.plurals.messaging_copy_error_too_long, r.max, r.max)
            is MessagePolicy.Result.Valid -> res(R.string.messaging_copy_error_cannot_send)
        }
        is MessagingError.Denied -> res(R.string.messaging_copy_error_denied, CircleCopy.denial(error.reason))
        MessagingError.StorageUnavailable -> res(R.string.messaging_copy_error_storage_unavailable)
        MessagingError.NotSignedIn -> res(R.string.messaging_copy_error_not_signed_in)
        MessagingError.NothingToRetry -> res(R.string.messaging_copy_error_nothing_to_retry)
        MessagingError.RetriesExhausted -> res(R.string.messaging_copy_error_retries_exhausted)
        // Says what is true and what to do, rather than "something went wrong". Opening a
        // conversation needs the network because only the server can name a new one; a conversation
        // already open keeps accepting messages offline, so this never appears for one of those.
        MessagingError.ConversationUnavailableOffline -> res(R.string.messaging_copy_error_new_conversation_offline)
    }
}
