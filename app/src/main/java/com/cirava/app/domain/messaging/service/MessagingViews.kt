package com.cirava.app.domain.messaging.service

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationOrganization
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.Draft
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.PendingOperation
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.RemoteReadReceipt
import java.time.Instant

/** One conversation as the list shows it: only what this person may see, already filtered. */
data class ConversationSummary(
    val conversation: Conversation,
    val membership: ConversationMembership,
    /** For a direct conversation, the other person; null for a circle conversation. */
    val other: AccountId?,
    val circleId: CircleId?,
    val circleName: String?,
    val participants: Int,
    val lastMessage: Message?,
    val unread: Int,
    val organization: ConversationOrganization,
    val draft: Draft?,
    val hasFailedSend: Boolean,
    val hasPendingSend: Boolean
) {
    val id get() = conversation.id
}

data class ConversationsView(
    val summaries: List<ConversationSummary>,
    val labels: Map<AccountId, PersonLabel>,
    val unreadTotal: Int,
    val now: Instant
)

/** One conversation as the detail screen shows it. Null where the person may not see it at all. */
data class ConversationView(
    val summary: ConversationSummary,
    /** Visible to this person: inside their interval, not hidden, in local order. */
    val messages: List<Message>,
    /** The first visible message this person has not read, if any. */
    val firstUnreadSequence: Long?,
    val participants: List<ConversationMembership>,
    val outbox: List<PendingOperation>,
    val receipts: List<RemoteReadReceipt>,
    val canSend: Boolean,
    val labels: Map<AccountId, PersonLabel>,
    val now: Instant
)

/** Someone this person may start a direct conversation with, and where they share an active circle. */
data class DirectCandidate(val account: AccountId, val sharedCircles: List<CircleId>, val label: PersonLabel?, val existing: Conversation?)

/** Whether an operation's delivery is still open. */
val DeliveryState.isOpen: Boolean get() = this is DeliveryState.LocalPending || this is DeliveryState.AwaitingRemote
