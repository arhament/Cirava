package com.cirava.backend.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.app.domain.messaging.DirectPairKey
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.ReactionPolicy
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.api.isUniqueViolation
import com.cirava.contract.v1.MessagingChangeKinds
import com.cirava.contract.v1.MessagingLimits
import com.cirava.contract.v1.MessagingReasons
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Why a messaging call was refused, in the service's own vocabulary; the route maps these to the wire. */
sealed interface MessagingFailure {
    data class Invalid(val reason: String, val message: String) : MessagingFailure

    /** Absent, or present and not this reader's to know about — the same answer on purpose. */
    data class NotFound(val reason: String) : MessagingFailure
    data class Denied(val reason: String) : MessagingFailure

    /** The row moved on since the caller read it. Never resolved by overwriting. */
    data class Conflict(val reason: String) : MessagingFailure
}

sealed interface MessagingOutcome<out T> {
    data class Ok<T>(val value: T) : MessagingOutcome<T>
    data class Err(val failure: MessagingFailure) : MessagingOutcome<Nothing>
}

/** A write's result, plus who should hear about it now. */
data class MessagingFanOut<T>(val value: T, val conversationId: UUID, val recipients: Set<UUID>)

/**
 * A send's result. [duplicate] is stated rather than inferred: the caller needs to know whether it
 * is looking at a message that was just created or at the one its own earlier attempt already made,
 * and guessing from an empty recipient set would be a coincidence rather than an answer.
 */
data class SendResult(val message: MessageRow, val duplicate: Boolean)

/** A conversation with the facts a reader is allowed to have about it. */
data class ConversationView(
    val conversation: Conversation,
    val members: List<MemberRow>,
    val lastSequence: Long,
    /** This reader's own read position, which is theirs whether or not they share it. */
    val myLastReadMessageId: UUID?
)

/** One page of history or of catch-up, with the cursor to continue by. */
data class HistoryPage(val messages: List<MessageRow>, val reactions: Map<UUID, List<ReactionRow>>, val acknowledged: Set<UUID>, val olderCursor: Long?)

data class SyncPage(
    val changes: List<ChangeRow>,
    val messages: Map<UUID, MessageRow>,
    val reactions: Map<UUID, List<ReactionRow>>,
    val members: List<MemberRow>,
    val acknowledged: Set<UUID>,
    val nextCursor: Long?,
    val hasMore: Boolean
)

/**
 * Messaging on the server (docs/adr/0045). The authority for **what was said, in what order, and
 * who may read it** — and nothing else.
 *
 * Every decision that could be "may they?" goes through `PermissionEvaluator` over rows, the same
 * evaluator the app runs. There is no second rule set here and no `if (role == …)` anywhere in this
 * file; where a rule looks like a role check it is because the evaluator was asked.
 *
 * Three properties this service exists to hold:
 *
 *  - **A retry is not a second message.** Every send is keyed on the id the device generated, and a
 *    repeat returns the message that already exists, with the sequence it already had.
 *  - **Order is allocated under the conversation's own lock.** Two devices sending at the same
 *    instant get two different positions, and every phone renders them the same way round.
 *  - **Nothing is claimed about a recipient that a recipient did not say.** `Delivered` comes from
 *    an acknowledgement and from nothing else.
 */
class MessagingService(
    private val db: Db,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    private val policy: MessagePolicy = MessagePolicy.InitialDefaults
) {

    // ---- reads ------------------------------------------------------------------------------------

    /** The conversations this account is part of, newest activity first, bounded. */
    suspend fun conversations(actor: UUID): List<ConversationView> = db.read { tx ->
        val now = clock.instant()
        ConversationStore.conversationsOf(tx, actor, MessagingLimits.MAX_CONVERSATIONS_PER_ACCOUNT).mapNotNull { c ->
            val id = UUID.fromString(c.id.value)
            // The list is narrowed by membership and then decided by the evaluator, per row.
            if (!allows(tx, actor, Action.ViewConversation, c, now)) return@mapNotNull null
            view(tx, c, actor)
        }
    }

    suspend fun conversation(actor: UUID, conversationId: UUID): MessagingOutcome<ConversationView> = db.read { tx ->
        val c = readable(tx, actor, conversationId) ?: return@read notFound()
        MessagingOutcome.Ok(view(tx, c, actor))
    }

    /**
     * A bounded window of history, newest first. [before] is the sequence to read above; absent means
     * the newest page.
     *
     * The reader's join-forward boundary is part of the query, so history from before they joined is
     * never fetched — not fetched and filtered, which is the difference between a privacy rule and a
     * privacy habit.
     */
    suspend fun history(actor: UUID, conversationId: UUID, before: Long?, limit: Int): MessagingOutcome<HistoryPage> = db.read { tx ->
        val c = readable(tx, actor, conversationId) ?: return@read notFound()
        val bounded = limit.coerceIn(1, MessagingLimits.MAX_HISTORY_PAGE)
        val me = ConversationStore.member(tx, conversationId, actor)!!
        val rows = ConversationStore.history(tx, conversationId, me.membership.joinedAt, before, bounded + 1)
        val page = rows.take(bounded)
        val ids = page.map { it.id }
        MessagingOutcome.Ok(
            HistoryPage(
                messages = page.sortedBy { it.sequence },
                reactions = ConversationStore.reactionsFor(tx, ids),
                acknowledged = ConversationStore.acknowledgedMessageIds(tx, ids),
                // Only when a further page actually exists: a cursor that returns nothing teaches a
                // client to keep asking.
                olderCursor = if (rows.size > bounded) page.lastOrNull()?.sequence else null
            )
        )
    }

    /**
     * Everything that happened after [after] — the authoritative catch-up path, and the one that
     * makes realtime an optimisation rather than a requirement.
     */
    suspend fun sync(actor: UUID, conversationId: UUID, after: Long, limit: Int): MessagingOutcome<SyncPage> = db.read { tx ->
        val c = readable(tx, actor, conversationId) ?: return@read notFound()
        val bounded = limit.coerceIn(1, MessagingLimits.MAX_SYNC_PAGE)
        val me = ConversationStore.member(tx, conversationId, actor)!!
        val raw = ConversationStore.changesAfter(tx, conversationId, after, bounded + 1)
        val hasMore = raw.size > bounded
        val changes = raw.take(bounded)
        val messageIds = changes.mapNotNull { it.messageId }.distinct()
        val messages = ConversationStore.messagesByIds(tx, messageIds)
        // Join-forward applies to catch-up exactly as it does to history: a change about a message
        // from before this member joined is dropped, not merely unrendered.
        val visible = messages.filterValues { !it.createdAt.isBefore(me.membership.joinedAt) }
        MessagingOutcome.Ok(
            SyncPage(
                changes = changes.filter { it.messageId == null || it.messageId in visible },
                messages = visible,
                reactions = ConversationStore.reactionsFor(tx, visible.keys),
                members = ConversationStore.members(tx, conversationId),
                acknowledged = ConversationStore.acknowledgedMessageIds(tx, visible.keys),
                nextCursor = changes.lastOrNull()?.sequence,
                hasMore = hasMore
            )
        )
    }

    // ---- opening conversations --------------------------------------------------------------------

    /**
     * The circle's one conversation, created on first ask. Idempotent, and safe against two devices
     * asking together: the unique index settles it and the loser reads the row that won.
     */
    suspend fun openCircleConversation(actor: UUID, circleId: UUID): MessagingOutcome<ConversationView> = db.transaction { tx ->
        val now = clock.instant()
        val gate = CircleAuthority.allows(tx, actor, Action.ViewCircle, Resource.CircleResource(CircleId(circleId.toString())), now)
        if (!gate) return@transaction MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.CONVERSATION_NOT_FOUND))

        val existing = ConversationStore.findForCircle(tx, circleId)
        val conversation = existing ?: run {
            val fresh = Conversation(
                id = ConversationId(UUID.randomUUID().toString()),
                kind = ConversationKind.Circle,
                circleId = CircleId(circleId.toString()),
                createdBy = AccountId(actor.toString()),
                createdAt = now
            )
            val inserted = runCatching { ConversationStore.insert(tx, fresh, directPairKey = null) }
            if (inserted.isFailure) {
                if (inserted.exceptionOrNull()?.isUniqueViolation() != true) throw inserted.exceptionOrNull()!!
                return@transaction MessagingOutcome.Err(MessagingFailure.Conflict(MessagingReasons.MALFORMED))
            }
            fresh
        }
        val id = UUID.fromString(conversation.id.value)
        reconcileCircleMembers(tx, id, circleId, now)
        val mine = ConversationStore.member(tx, id, actor)
        if (mine == null || mine.membership.state != ConversationMembershipState.Active) {
            return@transaction MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.NOT_A_MEMBER))
        }
        MessagingOutcome.Ok(view(tx, conversation, actor))
    }

    /**
     * The direct conversation with one other person, created on first ask.
     *
     * The relationship that opens it is an active shared circle, asked of the evaluator as
     * `StartDirectConversation`. The conversation that results has no circle of its own, so losing
     * that circle later does not close it — a decision ADR 0028 already made and this preserves.
     */
    suspend fun startDirect(actor: UUID, other: UUID): MessagingOutcome<ConversationView> = db.transaction { tx ->
        val now = clock.instant()
        if (actor == other) return@transaction invalid(MessagingReasons.MALFORMED, "A direct conversation needs two different people.")
        val allowed = CircleStore.circlesFor(tx, actor).any { circle ->
            val cid = UUID.fromString(circle.id.value)
            CircleAuthority.allows(tx, actor, Action.StartDirectConversation, Resource.MemberResource(circle.id, AccountId(other.toString())), now) &&
                CircleStore.getMembership(tx, cid, other)?.state == MembershipState.Active
        }
        if (!allowed) return@transaction MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.NOT_A_MEMBER))
        if (com.cirava.backend.trust.BlockStore.between(tx, actor, other)) return@transaction MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.PERSON_UNAVAILABLE))
        // A moderator's restriction (2026-11-29): no new direct conversations until it ends.
        if (com.cirava.backend.trust.Restrictions.active(tx, actor, now)) return@transaction MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.ACCOUNT_RESTRICTED))

        val pairKey = DirectPairKey.of(AccountId(actor.toString()), AccountId(other.toString())).value
        val existing = ConversationStore.findDirect(tx, pairKey)
        val conversation = existing ?: run {
            val fresh = Conversation(
                id = ConversationId(UUID.randomUUID().toString()),
                kind = ConversationKind.Direct,
                circleId = null,
                createdBy = AccountId(actor.toString()),
                createdAt = now
            )
            val inserted = runCatching { ConversationStore.insert(tx, fresh, directPairKey = pairKey) }
            when {
                inserted.isSuccess -> fresh
                // The other device won the race. Its row is the conversation; ours never existed.
                inserted.exceptionOrNull()?.isUniqueViolation() == true ->
                    return@transaction MessagingOutcome.Err(MessagingFailure.Conflict(MessagingReasons.MALFORMED))
                else -> throw inserted.exceptionOrNull()!!
            }
        }
        val id = UUID.fromString(conversation.id.value)
        ConversationStore.joinMember(tx, id, actor, now)
        ConversationStore.joinMember(tx, id, other, now)
        MessagingOutcome.Ok(view(tx, conversation, actor))
    }

    /** Leaving is always the person's own, even in a closed conversation. */
    suspend fun leave(actor: UUID, conversationId: UUID): MessagingOutcome<MessagingFanOut<Unit>> = db.transaction { tx ->
        val now = clock.instant()
        val c = ConversationStore.get(tx, conversationId) ?: return@transaction notFound()
        val gate = authorize(tx, actor, Action.LeaveConversation, c)
        if (gate != null) return@transaction MessagingOutcome.Err(gate)
        val recipients = ConversationStore.activeMemberIds(tx, conversationId) - actor
        ConversationStore.endMembership(tx, conversationId, actor, ConversationMembershipState.Left, now)
        val sequence = allocate(tx, conversationId)
        ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.MEMBERSHIP, accountId = actor, at = now))
        MessagingOutcome.Ok(MessagingFanOut(Unit, conversationId, recipients))
    }

    // ---- sending ----------------------------------------------------------------------------------

    /**
     * Sends a message, or returns the one this device already sent under the same id.
     *
     * The idempotency is read *and* enforced: the lookup answers the ordinary retry, and the unique
     * index answers two retries that arrive together. Both paths return the same canonical row, so a
     * device that lost a response never produces a second message saying the same thing.
     */
    suspend fun send(
        actor: UUID,
        conversationId: UUID,
        clientMessageId: UUID,
        operationId: UUID,
        rawBody: String,
        clientCreatedAt: Instant
    ): MessagingOutcome<MessagingFanOut<SendResult>> = db.transaction { tx ->
        val now = clock.instant()
        val body = when (val v = policy.validate(rawBody)) {
            is MessagePolicy.Result.Valid -> v.body
            is MessagePolicy.Result.Blank -> return@transaction invalid(MessagingReasons.MALFORMED, "A message needs something in it.")
            is MessagePolicy.Result.TooLong ->
                return@transaction invalid(MessagingReasons.MALFORMED, "A message is at most ${v.max} characters.")
        }
        // The lock is taken before the idempotency read, so a retry racing its own original cannot
        // slip between the two and allocate a second sequence.
        val c = ConversationStore.get(tx, conversationId, forUpdate = true) ?: return@transaction notFound()
        val gate = authorize(tx, actor, Action.SendMessage, c)
        if (gate != null) return@transaction MessagingOutcome.Err(gate)
        blockedDirect(tx, actor, c)?.let { return@transaction MessagingOutcome.Err(it) }

        ConversationStore.findByClientId(tx, conversationId, clientMessageId)?.let { already ->
            // Somebody else's id is a collision, not a takeover: refusing beats rewriting their message.
            if (already.senderId != actor) return@transaction MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.NOT_THE_SENDER))
            return@transaction MessagingOutcome.Ok(MessagingFanOut(SendResult(already, duplicate = true), conversationId, emptySet()))
        }

        val sequence = ConversationStore.allocateSequence(tx, conversationId)
        val row = MessageRow(
            id = UUID.randomUUID(), conversationId = conversationId, senderId = actor,
            clientMessageId = clientMessageId, operationId = operationId, sequence = sequence,
            body = body, createdAt = now, clientCreatedAt = clientCreatedAt
        )
        ConversationStore.insertMessage(tx, row)
        ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.MESSAGE, messageId = row.id, accountId = actor, at = now))
        // The durable event that wakes a phone which is not holding a socket open, written in the
        // same transaction as the message so an event that exists describes something that happened.
        //
        // **Only a new message.** An edit, a reaction, a read position and an acknowledgement all
        // reach a connected device over realtime and a disconnected one on its next sync; waking a
        // phone for a thumbs-up is how people learn to turn a product off. The payload carries ids
        // and a sequence and no words at all.
        outbox.append(
            tx, AGGREGATE, conversationId.toString(), "MessageSent",
            """{"conversationId":"$conversationId","messageId":"${row.id}","sequence":$sequence,"senderId":"$actor"}"""
        )
        MessagingOutcome.Ok(MessagingFanOut(SendResult(row, duplicate = false), conversationId, recipients(tx, conversationId, actor)))
    }

    /**
     * Edits one's own message, on top of the revision the editor was looking at.
     *
     * A mismatch is a conflict and nothing else: two people editing the same words is rare, and
     * silently picking a winner is how a family ends up reading something nobody wrote.
     */
    suspend fun edit(actor: UUID, conversationId: UUID, clientMessageId: UUID, ifRevision: Int, rawBody: String): MessagingOutcome<MessagingFanOut<MessageRow>> =
        db.transaction { tx ->
            val now = clock.instant()
            val body = when (val v = policy.validate(rawBody)) {
                is MessagePolicy.Result.Valid -> v.body
                is MessagePolicy.Result.Blank -> return@transaction invalid(MessagingReasons.MALFORMED, "An edit needs something in it.")
                is MessagePolicy.Result.TooLong ->
                    return@transaction invalid(MessagingReasons.MALFORMED, "A message is at most ${v.max} characters.")
            }
            val (c, message) = when (val found = lockedMessage(tx, actor, conversationId, clientMessageId, Action.EditOwnMessage)) {
                is MessagingOutcome.Ok -> found.value
                is MessagingOutcome.Err -> return@transaction found
            }
            if (message.isDeleted) return@transaction MessagingOutcome.Err(MessagingFailure.Conflict(MessagingReasons.ALREADY_DELETED))
            blockedDirect(tx, actor, c)?.let { return@transaction MessagingOutcome.Err(it) }
            if (!ConversationStore.applyEdit(tx, message.id, ifRevision, body, now)) {
                return@transaction MessagingOutcome.Err(MessagingFailure.Conflict(MessagingReasons.STALE_EDIT))
            }
            val conversationId = UUID.fromString(c.id.value)
            val sequence = allocate(tx, conversationId)
            ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.EDIT, messageId = message.id, accountId = actor, at = now))
            MessagingOutcome.Ok(MessagingFanOut(ConversationStore.getMessage(tx, message.id)!!, conversationId, recipients(tx, conversationId, actor)))
        }

    /** Removes one's own message for everyone: a tombstone keeps its place in the order. Idempotent. */
    suspend fun deleteForEveryone(actor: UUID, conversationId: UUID, clientMessageId: UUID): MessagingOutcome<MessagingFanOut<MessageRow>> = db.transaction { tx ->
        val now = clock.instant()
        val (c, message) = when (val found = lockedMessage(tx, actor, conversationId, clientMessageId, Action.DeleteOwnMessage)) {
            is MessagingOutcome.Ok -> found.value
            is MessagingOutcome.Err -> return@transaction found
        }
        val conversationId = UUID.fromString(c.id.value)
        if (message.isDeleted) return@transaction MessagingOutcome.Ok(MessagingFanOut(message, conversationId, emptySet()))
        ConversationStore.applyDeletion(tx, message.id, actor, now)
        val sequence = allocate(tx, conversationId)
        ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.DELETION, messageId = message.id, accountId = actor, at = now))
        MessagingOutcome.Ok(MessagingFanOut(ConversationStore.getMessage(tx, message.id)!!, conversationId, recipients(tx, conversationId, actor)))
    }

    /** Adds or withdraws one reaction. One per person, so a second replaces the first. */
    suspend fun react(actor: UUID, conversationId: UUID, clientMessageId: UUID, emoji: String?): MessagingOutcome<MessagingFanOut<MessageRow>> = db.transaction { tx ->
        val now = clock.instant()
        if (emoji != null && emoji !in ReactionPolicy.ALLOWED) {
            return@transaction invalid(MessagingReasons.UNSUPPORTED_REACTION, "That reaction is not one Cirava offers.")
        }
        val (c, message) = when (val found = lockedMessage(tx, actor, conversationId, clientMessageId, Action.ReactToMessage)) {
            is MessagingOutcome.Ok -> found.value
            is MessagingOutcome.Err -> return@transaction found
        }
        if (message.isDeleted) return@transaction MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.MESSAGE_NOT_FOUND))
        blockedDirect(tx, actor, c)?.let { return@transaction MessagingOutcome.Err(it) }
        val conversationId = UUID.fromString(c.id.value)
        if (emoji == null) ConversationStore.clearReaction(tx, message.id, actor) else ConversationStore.setReaction(tx, message.id, actor, emoji, now)
        val sequence = allocate(tx, conversationId)
        ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.REACTION, messageId = message.id, accountId = actor, at = now))
        MessagingOutcome.Ok(MessagingFanOut(message, conversationId, recipients(tx, conversationId, actor)))
    }

    /**
     * Records how far this person has read, and whether the others may be told.
     *
     * Monotonic and forgiving: a position behind the one already stored is accepted and ignored,
     * because a phone draining a queue after a tunnel is not making a mistake. A change is only
     * logged when the position actually moved, so a replayed queue does not fill the log.
     */
    suspend fun markRead(actor: UUID, conversationId: UUID, upToMessageId: UUID, share: Boolean): MessagingOutcome<MessagingFanOut<Unit>> =
        db.transaction { tx ->
            val now = clock.instant()
            val c = ConversationStore.get(tx, conversationId, forUpdate = true) ?: return@transaction notFound()
            val gate = authorize(tx, actor, Action.ViewConversation, c)
            if (gate != null) return@transaction MessagingOutcome.Err(gate)
            val target = ConversationStore.findByClientId(tx, conversationId, upToMessageId)
            if (target == null) {
                return@transaction MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.MESSAGE_NOT_FOUND))
            }
            val mine = ConversationStore.member(tx, conversationId, actor)!!
            val current = mine.lastReadMessageId?.let { ConversationStore.getMessage(tx, it)?.sequence } ?: 0L
            if (target.sequence <= current && mine.shareReadReceipts == share) {
                return@transaction MessagingOutcome.Ok(MessagingFanOut(Unit, conversationId, emptySet()))
            }
            val position = if (target.sequence > current) target.id else mine.lastReadMessageId!!
            ConversationStore.setReadPosition(tx, conversationId, actor, position, now, share)
            // Only a shared position is a change other people can see; a private one is logged for
            // this person's own other devices and nobody else is told.
            val sequence = allocate(tx, conversationId)
            ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.READ, messageId = position, accountId = actor, at = now))
            val audience = if (share) recipients(tx, conversationId, actor) else emptySet()
            MessagingOutcome.Ok(MessagingFanOut(Unit, conversationId, audience))
        }

    /**
     * Records that this device received these messages. **The only thing that produces Delivered.**
     *
     * Bounded, and silently skips anything the caller may not see or did not need to acknowledge —
     * acknowledging one's own message is meaningless rather than an error, and a device catching up
     * should not have to reason about which ids are worth sending.
     */
    suspend fun acknowledge(actor: UUID, conversationId: UUID, messageIds: List<UUID>): MessagingOutcome<MessagingFanOut<Int>> =
        db.transaction { tx ->
            val now = clock.instant()
            if (messageIds.size > MessagingLimits.MAX_ACKNOWLEDGE) {
                return@transaction invalid(MessagingReasons.MALFORMED, "At most ${MessagingLimits.MAX_ACKNOWLEDGE} messages per call.")
            }
            val c = ConversationStore.get(tx, conversationId, forUpdate = true) ?: return@transaction notFound()
            val gate = authorize(tx, actor, Action.ViewConversation, c)
            if (gate != null) return@transaction MessagingOutcome.Err(gate)
            val mine = ConversationStore.member(tx, conversationId, actor)!!
            var recorded = 0
            val senders = mutableSetOf<UUID>()
            for (id in messageIds.distinct()) {
                val m = ConversationStore.findByClientId(tx, conversationId, id) ?: continue
                if (m.senderId == actor) continue
                if (m.createdAt.isBefore(mine.membership.joinedAt)) continue
                if (!ConversationStore.acknowledge(tx, m.id, actor, now)) continue
                val sequence = allocate(tx, conversationId)
                ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.ACKNOWLEDGEMENT, messageId = m.id, accountId = actor, at = now))
                senders += m.senderId
                recorded += 1
            }
            // Only the senders are told, because only they have anything to learn from it.
            MessagingOutcome.Ok(MessagingFanOut(recorded, conversationId, senders))
        }

    // ---- membership reconciliation ------------------------------------------------------------------

    /**
     * Brings a circle conversation's membership in line with the circle's.
     *
     * Joining opens a **new** interval from now, so a member who joins today does not acquire what
     * was said last year. Leaving the circle ends the interval, and the change is logged, so the
     * other devices learn it by the same path as everything else.
     */
    fun reconcileCircleMembers(tx: Tx, conversationId: UUID, circleId: UUID, now: Instant) {
        val circleMembers = CircleStore.memberships(tx, circleId)
        val active = circleMembers.filter { it.state == MembershipState.Active }.associateBy { UUID.fromString(it.accountId.value) }
        val existing = ConversationStore.members(tx, conversationId).associateBy { UUID.fromString(it.membership.accountId.value) }
        for ((account, circleMembership) in active) {
            val current = existing[account]
            // **The circle's interval is the authority for a circle conversation's.** A removal is only
            // noticed here, when somebody next opens the conversation, so a person who left and rejoined
            // can arrive still marked Active with their original `joinedAt` — and would then be handed
            // everything said while they were outside the circle. Comparing against the circle
            // membership's own start closes that: if their current circle interval began after their
            // conversation interval, the conversation interval restarts with it.
            val rejoined = current != null &&
                current.membership.state == ConversationMembershipState.Active &&
                circleMembership.since.isAfter(current.membership.joinedAt)
            if (current?.membership?.state == ConversationMembershipState.Active && !rejoined) continue
            // A rejoin starts a new interval at the moment the *circle* took them back, never a
            // backdated one — the rule ADR 0027 states and the reason a rejoin is not a history grant.
            val from = if (rejoined) circleMembership.since else now
            ConversationStore.restartMember(tx, conversationId, account, from)
            val sequence = ConversationStore.allocateSequence(tx, conversationId)
            ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.MEMBERSHIP, accountId = account, at = now))
        }
        for ((account, row) in existing) {
            if (account in active || row.membership.state != ConversationMembershipState.Active) continue
            ConversationStore.endMembership(tx, conversationId, account, ConversationMembershipState.Removed, now)
            val sequence = ConversationStore.allocateSequence(tx, conversationId)
            ConversationStore.appendChange(tx, ChangeRow(conversationId, sequence, MessagingChangeKinds.MEMBERSHIP, accountId = account, at = now))
        }
    }

    // ---- upkeep -------------------------------------------------------------------------------------

    /**
     * Messaging's retention, stated rather than left to happen (docs/adr/0045).
     *
     * A conversation **is** the history a family expects to keep, so messages are not dropped for
     * age: a chat that quietly deleted itself after a week would be broken, not private. What is
     * bounded is everything around them.
     *
     *  - The **change log** is pruned after [changeWindow]. It is bookkeeping for catching up, holds
     *    references rather than content, and a device offline longer than the window reads history
     *    instead — slower, and complete.
     *  - A conversation **nobody is in any more** is closed, and deleted once it has been closed for
     *    [closedWindow]. That is the only path by which a message is dropped for age, and it is
     *    reached only after the conversation itself has been dead for the whole window.
     *
     * Everything else goes with the thing it belongs to: with the circle, with the account, or when
     * its sender asks to be forgotten. Nothing here is a timer on somebody's words.
     */
    suspend fun runUpkeep(changeWindow: java.time.Duration, closedWindow: java.time.Duration): Upkeep = db.transaction { tx ->
        val now = clock.instant()
        val closed = ConversationStore.closeAbandoned(tx, now)
        val prunedChanges = ConversationStore.pruneChanges(tx, now.minus(changeWindow))
        val dropped = ConversationStore.deleteClosedBefore(tx, now.minus(closedWindow))
        Upkeep(closed, prunedChanges, dropped)
    }

    data class Upkeep(val closed: Int, val prunedChanges: Int, val droppedConversations: Int)

    /**
     * A message [actor] can see, for a report (2026-11-29): the conversation is readable to them, the message was sent
     * after they joined (the history rule) and was not deleted for everyone. Null otherwise, never "forbidden".
     */
    fun visibleMessage(tx: Tx, actor: UUID, conversationId: UUID, clientMessageId: UUID): MessageRow? {
        readable(tx, actor, conversationId) ?: return null
        val me = ConversationStore.member(tx, conversationId, actor) ?: return null
        val m = ConversationStore.findByClientId(tx, conversationId, clientMessageId) ?: return null
        if (m.deletedAt != null || m.createdAt.isBefore(me.membership.joinedAt)) return null
        return m
    }

    // ---- helpers ------------------------------------------------------------------------------------

    /** The conversation, if this reader may see it at all; null is reported as absent, never forbidden. */
    private fun readable(tx: Tx, actor: UUID, conversationId: UUID): Conversation? {
        val c = ConversationStore.get(tx, conversationId) ?: return null
        return if (allows(tx, actor, Action.ViewConversation, c, clock.instant())) c else null
    }

    /**
     * The conversation and the message, locked, once [action] is allowed on **that message**.
     *
     * The message is read before the rule is asked, because the rule needs to know who sent it: the
     * resource names the sender and the evaluator refuses somebody else's message itself
     * (docs/adr/0045). This service compares no sender to no reader anywhere.
     */
    private fun lockedMessage(
        tx: Tx,
        actor: UUID,
        conversationId: UUID,
        clientMessageId: UUID,
        action: Action
    ): MessagingOutcome<Pair<Conversation, MessageRow>> {
        // The conversation is locked first and always, so two writers on one conversation serialise
        // in the same order however they arrived, and a sequence is never allocated without the lock.
        val c = ConversationStore.get(tx, conversationId, forUpdate = true)
            ?: return MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.CONVERSATION_NOT_FOUND))
        val message = ConversationStore.findByClientId(tx, conversationId, clientMessageId)
            ?: return MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.MESSAGE_NOT_FOUND))
        val mine = ConversationStore.member(tx, message.conversationId, actor)
        // A message from before this reader joined is absent to them, not forbidden.
        if (mine == null || message.createdAt.isBefore(mine.membership.joinedAt)) {
            return MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.MESSAGE_NOT_FOUND))
        }
        val resource = Resource.MessageResource(
            c.id, c.circleId, MessageId(message.id.toString()), AccountId(message.senderId.toString())
        )
        val gate = decide(tx, actor, action, c, resource)
        if (gate != null) return MessagingOutcome.Err(gate)
        return MessagingOutcome.Ok(c to message)
    }

    /**
     * The other person in a direct conversation, if [actor] may write in it now (docs/adr/0050). A call
     * is placed by whoever may `SendMessage` there, so calls carry no second rule; a circle conversation
     * or one that no longer has exactly two active members has no partner to call.
     */
    fun directPartner(tx: Tx, actor: UUID, conversationId: UUID): MessagingOutcome<UUID> {
        val c = ConversationStore.get(tx, conversationId) ?: return notFound()
        authorize(tx, actor, Action.SendMessage, c)?.let { return MessagingOutcome.Err(it) }
        if (c.kind != ConversationKind.Direct) return MessagingOutcome.Err(MessagingFailure.Invalid(MessagingReasons.MALFORMED, "Calls are between two people, in a direct conversation."))
        blockedDirect(tx, actor, c)?.let { return MessagingOutcome.Err(it) }
        val others = ConversationStore.activeMemberIds(tx, conversationId) - actor
        return if (others.size == 1) MessagingOutcome.Ok(others.single())
        else MessagingOutcome.Err(MessagingFailure.Denied(MessagingReasons.NOT_A_MEMBER))
    }

    /**
     * A direct conversation where either person blocked the other takes no new words, edits, reactions or calls
     * (2026-11-29). History stays readable. Circle conversations are unchanged (policy B5).
     */
    private fun blockedDirect(tx: Tx, actor: UUID, c: Conversation): MessagingFailure? {
        if (c.kind != ConversationKind.Direct) return null
        val others = ConversationStore.activeMemberIds(tx, UUID.fromString(c.id.value)) - actor
        return if (others.any { com.cirava.backend.trust.BlockStore.between(tx, actor, it) }) MessagingFailure.Denied(MessagingReasons.PERSON_UNAVAILABLE) else null
    }

    private fun authorize(tx: Tx, actor: UUID, action: Action, c: Conversation): MessagingFailure? =
        decide(tx, actor, action, c, Resource.ConversationResource(c.id, c.circleId))

    private fun decide(tx: Tx, actor: UUID, action: Action, c: Conversation, resource: Resource): MessagingFailure? {
        val context = CircleAuthority.conversationContext(tx, UUID.fromString(c.id.value), actor, clock.instant())
            ?: return MessagingFailure.NotFound(MessagingReasons.CONVERSATION_NOT_FOUND)
        return when (val decision = PermissionEvaluator.evaluate(AccountId(actor.toString()), action, resource, context)) {
            is Decision.Allowed -> null
            is Decision.Denied ->
                // A refusal that means "this conversation is not yours at all" is reported as absent,
                // for the same reason the read is: a 403 on an id confirms the id exists, and for a
                // direct conversation that is a disclosure about two people. A refusal about *what*
                // may be done inside a conversation the person can see stays a refusal.
                if (decision.reason in NO_ACCESS_AT_ALL) {
                    MessagingFailure.NotFound(MessagingReasons.CONVERSATION_NOT_FOUND)
                } else {
                    MessagingFailure.Denied(decision.reason.name)
                }
        }
    }

    private fun allows(tx: Tx, actor: UUID, action: Action, c: Conversation, now: Instant): Boolean {
        val context = CircleAuthority.conversationContext(tx, UUID.fromString(c.id.value), actor, now) ?: return false
        val resource = Resource.ConversationResource(c.id, c.circleId)
        return PermissionEvaluator.evaluate(AccountId(actor.toString()), action, resource, context) is Decision.Allowed
    }

    /** Who should be told about a change: the other active members, and nobody else. */
    private fun recipients(tx: Tx, conversationId: UUID, actor: UUID): Set<UUID> =
        ConversationStore.activeMemberIds(tx, conversationId) - actor

    private fun allocate(tx: Tx, conversationId: UUID): Long = ConversationStore.allocateSequence(tx, conversationId)

    private fun view(tx: Tx, c: Conversation, actor: UUID): ConversationView {
        val id = UUID.fromString(c.id.value)
        val members = ConversationStore.members(tx, id)
        val mine = members.firstOrNull { it.membership.accountId.value == actor.toString() }
        return ConversationView(
            conversation = c,
            members = members,
            lastSequence = ConversationStore.lastSequence(tx, id) ?: 0L,
            myLastReadMessageId = mine?.lastReadClientMessageId
        )
    }

    private companion object {
        /** The outbox aggregate type, which `PushFanOut` matches on to find who to wake. */
        const val AGGREGATE = "Conversation"

        /**
         * Denials that mean the conversation is not this person's to know about, as opposed to
         * refusals about what they may do inside one they can see.
         *
         * `ConversationClosed` and `NotTheSender` are deliberately absent: somebody who can read a
         * conversation is entitled to be told *why* an action in it was refused, and pretending the
         * whole thing vanished would be a worse answer than the truth.
         */
        val NO_ACCESS_AT_ALL = setOf(
            com.cirava.app.domain.permission.DenialReason.NotAConversationMember,
            com.cirava.app.domain.permission.DenialReason.ConversationMembershipEnded,
            com.cirava.app.domain.permission.DenialReason.MembershipNotActive,
            com.cirava.app.domain.permission.DenialReason.NotAMember,
            com.cirava.app.domain.permission.DenialReason.CircleNotActive
        )
    }

    private fun <T> notFound(): MessagingOutcome<T> = MessagingOutcome.Err(MessagingFailure.NotFound(MessagingReasons.CONVERSATION_NOT_FOUND))
    private fun <T> invalid(reason: String, message: String): MessagingOutcome<T> =
        MessagingOutcome.Err(MessagingFailure.Invalid(reason, message))
}
