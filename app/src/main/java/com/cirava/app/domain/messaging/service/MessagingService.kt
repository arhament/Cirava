package com.cirava.app.domain.messaging.service

import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.circle.Membership
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.app.domain.messaging.ConversationMembershipTransitions
import com.cirava.app.domain.messaging.ConversationOrganization
import com.cirava.app.domain.messaging.ConversationReadState
import com.cirava.app.domain.messaging.ConversationRecord
import com.cirava.app.domain.messaging.DeliveryState
import com.cirava.app.domain.messaging.DirectPairKey
import com.cirava.app.domain.messaging.Draft
import com.cirava.app.domain.messaging.FailureReason
import com.cirava.app.domain.messaging.Message
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagePolicy
import com.cirava.app.domain.messaging.MessageState
import com.cirava.app.domain.messaging.MessagingError
import com.cirava.app.domain.messaging.MessagingEvent
import com.cirava.app.domain.messaging.RemoteConversation
import com.cirava.app.domain.messaging.MessagingIndex
import com.cirava.app.domain.messaging.MessagingOutcome
import com.cirava.app.domain.messaging.MessagingPreferences
import com.cirava.app.domain.messaging.MessagingRepository
import com.cirava.app.domain.messaging.MessagingStorageException
import com.cirava.app.domain.messaging.MessagingStoreStatus
import com.cirava.app.domain.messaging.ConversationHandle
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.PendingOperation
import com.cirava.app.domain.messaging.PersonLabel
import com.cirava.app.domain.messaging.Reaction
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.RemoteChange
import com.cirava.app.domain.messaging.RemoteMessagingDelivery
import com.cirava.app.domain.messaging.RemoteReadReceipt
import com.cirava.app.domain.messaging.RetryPolicy
import com.cirava.app.domain.messaging.SendOperation
import com.cirava.app.domain.messaging.SendResult
import com.cirava.app.domain.messaging.SyncAck
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.util.Optional
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every messaging mutation and every read behind the screens (docs/adr/0027–0030).
 *
 * - **Ownership**: the store is bound to the signed-in account and to nobody else; the
 *   session observer binds, unbinds and wipes it as the session moves.
 * - **Membership** of a circle conversation is reconciled from the circle on every read
 *   and write that touches it: join-forward, never backdated; terminal at once, with
 *   the owner's cached messages purged.
 * - **Authorization** is the evaluator's conversation rule on every protected operation,
 *   with the own-record facts (sender, interval) checked here.
 * - **Sending** validates, authorizes, persists, then offers the operation to a gateway
 *   *if one is bound*. None is on this build, so every send rests at AwaitingRemote and
 *   nothing ever says Sent.
 * - **Ingestion** is the only producer of MessageReceived: authorized, deduplicated by
 *   message id, held to the interval, and never trusted for anything it does not carry.
 */
@Singleton
class MessagingService @Inject constructor(
    private val repository: MessagingRepository,
    private val circles: CircleRepository,
    private val identity: IdentityRepository,
    private val gateway: Optional<MessagingSyncGateway>,
    private val remote: Optional<RemoteMessagingDelivery>,
    private val policy: MessagePolicy,
    private val retry: RetryPolicy,
    private val clock: Clock,
    private val scope: CoroutineScope
) {
    private val mutex = Mutex()
    private var started = false

    /** Guarded by [mutex]. */
    private var remoteJob: Job? = null

    private val openMutable = MutableStateFlow<ConversationId?>(null)
    /** The conversation the person is looking at right now, for notification suppression. Written by the detail screen. */
    val openConversation: StateFlow<ConversationId?> = openMutable.asStateFlow()

    fun setOpenConversation(id: ConversationId?) { openMutable.value = id }

    /**
     * Idempotent. Follows the session: bind on Authenticated, unbind on Expired, wipe on
     * sign-out or revocation (docs/adr/0029). Follows the circles too: any circle event
     * reconciles every conversation at once, so a removal reaches the screens now, not on
     * their next read (docs/adr/0027 B).
     */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            // Settle the stored session **before** reacting to any state.
            //
            // `sessionState` is a StateFlow whose initial value is `Unauthenticated`, and the
            // identity repository restores the stored session asynchronously. Collecting straight
            // away therefore delivered `Unauthenticated` first — and `onSessionLocked` treats that
            // as a sign-out and calls `repository.wipe()`. So every cold start destroyed this
            // phone's conversation cache *and its queued-but-unsent messages* before anyone knew
            // whether there was a session at all.
            //
            // Found by the Phase 17 offline gate: a message queued with the network down survived
            // being force-stopped, and then vanished the moment the app was launched again. The
            // encrypted record was on disk the whole time; the app deleted it.
            //
            // `awaitSessionState` reads the store under the repository's own lock and returns the
            // evaluated state, so by the time it returns the flow holds a verdict rather than a
            // placeholder, and the first value this collector sees is that verdict.
            identity.awaitSessionState()
            identity.sessionState.collect { state -> onSession(state) }
        }
        scope.launch {
            circles.events.collect { onCircleChange() }
        }
    }

    private suspend fun onCircleChange() = mutex.withLock {
        val me = repository.owner.value ?: return@withLock
        val index = boundIndex(me) ?: return@withLock
        reconcileAllLocked(index, clock.instant())
    }

    private suspend fun onSession(state: SessionState) {
        val drainAfterwards = mutex.withLock { onSessionLocked(state) }
        // Outside the lock, because draining talks to the network and must not hold the service
        // still while it does (docs/adr/0045).
        if (drainAfterwards) drain()
    }

    private suspend fun onSessionLocked(state: SessionState): Boolean {
        when (state) {
            is SessionState.Authenticated -> {
                repository.bind(state.session.accountId)
                attachRemoteLocked()
                return true
            }
            is SessionState.Expired -> { detachRemoteLocked(); openMutable.value = null; repository.unbind() }
            SessionState.Unauthenticated, SessionState.Revoked, SessionState.RecoveryRequired, SessionState.Locked -> {
                detachRemoteLocked(); openMutable.value = null; repository.wipe()
            }
        }
        return false
    }

    /**
     * Sends everything this phone is still holding (docs/adr/0045).
     *
     * This is what was missing. Phase 10 wrote the queue — a message that could not leave rests at
     * `AwaitingRemote` or `Failed`, and follow-ups wait in each conversation's outbox — but the only
     * way out was `retry`, which is explicit and foreground: a person had to notice a failed message
     * and tap it. So "waiting to sync" was true and stayed true, and a message typed in a tunnel
     * never left by itself.
     *
     * Called when a session becomes usable and on an explicit refresh. Three properties matter:
     *
     *  - **Oldest first.** Within a conversation the queue is drained in local sequence order, so
     *    two messages typed offline arrive in the order they were typed.
     *  - **Sends never collapse.** Two messages are two intents and both go. This is why messaging
     *    keeps its own queue rather than the planner's, which collapses by key — right for "mark
     *    read" and destructive for "Hello" followed by "Are you home?".
     *  - **Replay is safe by construction.** Every operation carries the id the device generated and
     *    every server write keyed on one is idempotent, so a drain that runs twice, or one that
     *    raced a manual retry, cannot produce a second message.
     *
     * Stops at the first unreachable answer: if the network is still gone there is nothing to learn
     * from trying the rest, and a queue that hammers a dead connection is how a battery goes.
     */
    suspend fun drain(): Int {
        if (!gateway.isPresent) return 0
        val me = repository.owner.value ?: return 0
        var sent = 0
        val conversations = mutex.withLock { boundIndex(me)?.conversations?.map { it.id } } ?: return 0
        for (id in conversations) {
            val record = repository.getConversation(id) ?: continue
            val waiting = record.messages
                .filter { it.senderId == me && it.delivery.stillOwed }
                .sortedBy { it.localSequence }
            for (message in waiting) {
                val result = mutex.withLock { offerSendLocked(me, message.copy(delivery = DeliveryState.LocalPending)) }
                // A dead network or a rate limit stops the whole drain: there is nothing to learn
                // from trying the rest, and a queue that hammers a closed connection is how a
                // battery goes. A refusal about *this* message is skipped and the rest continue.
                if (result is SendResult.Failed && result.reason.stopsTheDrain) return sent
                if (result is SendResult.Sent) sent += 1
            }
            val followUps = repository.getConversation(id)?.outbox.orEmpty().sortedBy { it.createdAt }
            if (followUps.isEmpty()) continue
            val conversation = mutex.withLock { boundIndex(me)?.conversation(id) } ?: continue
            for (op in followUps) mutex.withLock { offerFollowUpLocked(me, conversation, op) }
        }
        return sent
    }

    /**
     * A failure that says the *connection* is the problem, not this message.
     *
     * These end the drain, because the next message would meet the same wall. Everything else —
     * a rejection, a lost authorisation, a conversation that is gone — is about one message, so the
     * drain steps over it and carries on with the queue behind it.
     */
    private val FailureReason.stopsTheDrain: Boolean
        get() = this == FailureReason.NoRemote || this == FailureReason.RateLimited || this == FailureReason.Unavailable

    /**
     * A send this phone still owes the server.
     *
     * Deliberately **not** `isOpen`, which means "a send in flight" and excludes `Failed` — and a
     * message typed with no network is precisely a `Failed` one. Reusing `isOpen` here made the
     * drain find nothing at all, which is the failure it exists to prevent. A failure only the
     * person can resolve, such as a rejection, is not owed: it is finished, and wrongly.
     */
    private val DeliveryState.stillOwed: Boolean
        get() = this is DeliveryState.LocalPending ||
            this is DeliveryState.AwaitingRemote ||
            (this is DeliveryState.Failed && retryable)

    /**
     * A push said a conversation moved: read what changed, store it, and only then return (2026-11-24).
     *
     * The same pull a realtime frame causes, from the same stored cursor, but awaited — the process may
     * have been started by this push and may be stopped the moment the caller returns, so the job that
     * normally collects frames can be neither assumed to exist yet nor left to finish alone.
     */
    suspend fun syncOnWakeUp(): Int {
        val state = identity.awaitSessionState() as? SessionState.Authenticated ?: return 0
        mutex.withLock { onSessionLocked(state) }
        val gateway = gateway.orElse(null) ?: return 0
        val cursor = runCatching { repository.getIndex().cursor }.getOrNull()
        val batch = try { gateway.pull(cursor) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null } ?: return 0
        return if (batch.changes.isEmpty() && batch.conversations.isEmpty()) 0 else ingest(batch)
    }

    private fun attachRemoteLocked() {
        if (remoteJob != null || !remote.isPresent) return
        remoteJob = scope.launch { remote.get().batches().collect { batch -> ingest(batch) } }
    }

    private fun detachRemoteLocked() {
        remoteJob?.cancel()
        remoteJob = null
    }

    // ---- reads ---------------------------------------------------------------------------------

    suspend fun conversationsFor(me: AccountId): ConversationsView = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return ConversationsView(emptyList(), emptyMap(), 0, now)
        val reconciled = reconcileAllLocked(index, now)
        val summaries = reconciled.conversations.mapNotNull { c -> summaryLocked(me, reconciled, c, now) }
        ConversationsView(summaries.sortedWith(listOrder), reconciled.labels.associateBy { it.accountId }, summaries.filterNot { it.organization.muted }.sumOf { it.unread }, now)
    }

    suspend fun conversation(me: AccountId, id: ConversationId): ConversationView? = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return null
        val c = index.conversation(id) ?: return null
        val reconciled = reconcileLocked(index, c, now)
        val conversation = reconciled.conversation(id) ?: return null
        val decision = authorizeLocked(me, Action.ViewConversation, conversation, reconciled)
        if (!decision.isAllowed) return null
        val summary = summaryLocked(me, reconciled, conversation, now) ?: return null
        val record = repository.getConversation(id) ?: ConversationRecord.empty(id)
        val visible = visibleLocked(me, reconciled, record)
        val lastRead = reconciled.readState(id)?.lastReadSequence ?: -1
        val firstUnread = visible.firstOrNull { it.senderId != me && it.localSequence > lastRead }?.localSequence
        val canSend = authorizeLocked(me, Action.SendMessage, conversation, reconciled).isAllowed
        ConversationView(summary, visible, firstUnread, reconciled.membershipsOf(id), record.outbox, record.receipts, canSend, reconciled.labels.associateBy { it.accountId }, now)
    }

    /** The evaluator's answer for opening a conversation, used by the notification target resolver. */
    suspend fun authorizeView(me: AccountId, id: ConversationId): Decision = mutex.withLock {
        val index = boundIndex(me) ?: return Decision.Denied(DenialReason.NotAConversationMember)
        val c = index.conversation(id) ?: return Decision.Denied(DenialReason.NotAConversationMember)
        val reconciled = reconcileLocked(index, c, clock.instant())
        val conversation = reconciled.conversation(id) ?: return Decision.Denied(DenialReason.NotAConversationMember)
        authorizeLocked(me, Action.ViewConversation, conversation, reconciled)
    }

    /** The circle a conversation names, for the notification's "In <circle>" line. Null for a direct conversation or an unknown one. */
    suspend fun circleOf(me: AccountId, id: ConversationId): CircleId? = mutex.withLock {
        boundIndex(me)?.conversation(id)?.circleId
    }

    /** Conversations this person muted on this phone. Read by the notification policy. */
    suspend fun mutedConversations(me: AccountId): Set<ConversationId> = mutex.withLock {
        boundIndex(me)?.organization?.filter { it.muted }?.map { it.conversationId }?.toSet() ?: emptySet()
    }

    /** People this person may message directly right now: active co-members of an active circle. Never a search. */
    suspend fun directCandidates(me: AccountId): List<DirectCandidate> = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return emptyList()
        val shared = sharedActiveCircles(me, now)
        val byAccount = mutableMapOf<AccountId, MutableList<CircleId>>()
        shared.forEach { (circle, members) -> members.forEach { m -> if (m != me) byAccount.getOrPut(m) { mutableListOf() }.add(circle.id) } }
        byAccount.map { (account, circleIds) ->
            val existing = index.directIndex[DirectPairKey.of(me, account)]?.let(index::conversation)?.takeIf { it.isActive }
            DirectCandidate(account, circleIds.sortedBy { it.value }, index.label(account), existing)
        }.sortedBy { it.account.value }
    }

    /** Active members of every active circle this person is an active member of, by circle. */
    private suspend fun sharedActiveCircles(me: AccountId, now: Instant): List<Pair<Circle, List<AccountId>>> {
        val mine = circles.observeCirclesFor(me).first()
        return mine.filter { CircleLifecyclePolicy.isActive(it, now) }.mapNotNull { circle ->
            val members = circles.getMemberships(circle.id)
            if (members.none { it.accountId == me && it.state == MembershipState.Active }) null
            else circle to members.filter { it.state == MembershipState.Active }.map { it.accountId }
        }
    }

    // ---- conversations -------------------------------------------------------------------------

    /**
     * Asks the server to name a conversation this phone is opening for the first time.
     *
     * Returns `Ok(id)` with the server's id, `Ok(null)` when there is no gateway on this build at
     * all — the local-only configuration, where a local id is the honest answer because nothing will
     * ever be addressed to a server — and `Err` when a server exists and would not open it.
     *
     * Offline is an error here rather than a local id, and that is the whole point of the method:
     * the alternative is a conversation whose id no server will recognise when the network returns,
     * which is the defect this repairs. An *existing* conversation is unaffected and still queues
     * offline exactly as before.
     */
    private suspend fun openOnServer(ask: suspend (MessagingSyncGateway) -> ConversationHandle): MessagingOutcome<ConversationId?> {
        val gw = gateway.orElse(null) ?: return MessagingOutcome.Ok(null)
        return when (val handle = ask(gw)) {
            is ConversationHandle.Open -> MessagingOutcome.Ok(handle.serverId)
            ConversationHandle.Offline -> MessagingOutcome.Err(MessagingError.ConversationUnavailableOffline)
            is ConversationHandle.Refused -> MessagingOutcome.Err(handle.error)
        }
    }

    /** The circle's one conversation, created on first use; membership reconciled now. */
    suspend fun openCircleConversation(me: AccountId, circleId: CircleId): MessagingOutcome<Conversation> = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val circle = circles.getCircle(circleId) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val mine = circles.getMembership(circleId, me)
        val gate = PermissionEvaluator.evaluate(me, Action.ViewCircle, Resource.CircleResource(circleId), AuthorizationContext(circle, mine, now = now))
        if (gate is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(gate.reason))
        val existing = index.circleIndex[circleId]?.let(index::conversation)
        // A conversation this phone has not opened yet must be named by the server, because the
        // server is what every message is addressed to. Minting a local id here is what made circle
        // messaging fail end to end: the id went into `POST /v1/conversations/{id}/messages`, the
        // server had never issued it, and the send was correctly refused. An id already held is
        // reused without asking, so an opened conversation keeps working with no route.
        val opened = if (existing == null) openOnServer { it.openCircleConversation(circleId) } else null
        if (opened is MessagingOutcome.Err) return opened
        val serverId = (opened as? MessagingOutcome.Ok)?.value
        val conversation = existing ?: Conversation(serverId ?: newId(), ConversationKind.Circle, circleId, me, now)
        val withConversation = if (existing == null) index.withConversation(conversation).copy(circleIndex = index.circleIndex + (circleId to conversation.id)) else index
        val reconciled = reconcileCircleLocked(withConversation, conversation, circle, now)
        write { reconciled }?.let { return it }
        if (existing == null) repository.appendEvent(MessagingEvent.ConversationCreated(conversation, me, now))
        MessagingOutcome.Ok(reconciled.conversation(conversation.id)!!)
    }

    /** One direct conversation per pair, only between active co-members of an active circle (docs/adr/0028). */
    suspend fun startDirect(me: AccountId, other: AccountId): MessagingOutcome<Conversation> = mutex.withLock {
        val now = clock.instant()
        if (me == other) return MessagingOutcome.Err(MessagingError.Denied(DenialReason.CannotActOnSelf))
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val key = DirectPairKey.of(me, other)
        index.directIndex[key]?.let(index::conversation)?.takeIf { it.isActive }?.let { return MessagingOutcome.Ok(it) }
        // The relationship: a circle where the evaluator lets me start this, and the other is an active member.
        val allowed = sharedActiveCircles(me, now).any { (circle, _) ->
            val decision = PermissionEvaluator.evaluate(
                me, Action.StartDirectConversation, Resource.MemberResource(circle.id, other),
                AuthorizationContext(circle, circles.getMembership(circle.id, me), circles.getMembership(circle.id, other), now)
            )
            decision.isAllowed
        }
        if (!allowed) return MessagingOutcome.Err(MessagingError.NoSharedCircle)
        // Named by the server, for the reason `openCircleConversation` records.
        val opened = openOnServer { it.openDirectConversation(other) }
        if (opened is MessagingOutcome.Err) return opened
        val conversation = Conversation((opened as? MessagingOutcome.Ok)?.value ?: newId(), ConversationKind.Direct, null, me, now)
        val next = index.withConversation(conversation)
            .withMembership(ConversationMembership(conversation.id, me, ConversationMembershipState.Active, now))
            .withMembership(ConversationMembership(conversation.id, other, ConversationMembershipState.Active, now))
            .copy(directIndex = index.directIndex + (key to conversation.id))
        write { next }?.let { return it }
        repository.appendEvent(MessagingEvent.ConversationCreated(conversation, me, now))
        MessagingOutcome.Ok(conversation)
    }

    /** Direct only: the circle governs a circle conversation. Access ends now; the cache is purged. */
    suspend fun leave(me: AccountId, id: ConversationId): MessagingOutcome<Unit> = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val conversation = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        if (conversation.kind == ConversationKind.Circle) return MessagingOutcome.Err(MessagingError.Denied(DenialReason.ResourceMismatch))
        val decision = authorizeLocked(me, Action.LeaveConversation, conversation, index)
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        val mine = index.membership(id, me)!!
        if (!ConversationMembershipTransitions.canTransition(mine.state, ConversationMembershipState.Left)) return MessagingOutcome.Err(MessagingError.ConversationClosed)
        val next = index.withMembership(mine.copy(state = ConversationMembershipState.Left, leftAt = now))
            .withConversation(conversation.copy(lifecycle = ConversationLifecycle.Closed(now)))
            .withDraft(null, id)
            .copy(directIndex = index.directIndex.filterValues { it != id })
        write { next }?.let { return it }
        runCatching { repository.deleteConversation(id) }
        repository.appendEvent(MessagingEvent.ParticipantLeft(id, me, now))
        MessagingOutcome.Ok(Unit)
    }

    // ---- messages ------------------------------------------------------------------------------

    suspend fun send(me: AccountId, id: ConversationId, raw: String): MessagingOutcome<SendResult> = mutex.withLock {
        val now = clock.instant()
        val body = when (val v = policy.validate(raw)) {
            is MessagePolicy.Result.Valid -> v.body
            else -> return MessagingOutcome.Err(MessagingError.InvalidBody(v))
        }
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val c = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val reconciled = reconcileLocked(index, c, now)
        val conversation = reconciled.conversation(id)!!
        val decision = authorizeLocked(me, Action.SendMessage, conversation, reconciled)
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        var created: Message? = null
        val appended = runCatching {
            repository.updateConversationAndIndex(
                id,
                conversation = { r -> r.append { seq -> Message(newMessageId(), id, me, now, body, seq, newOperationId()).also { created = it } } },
                index = { it.withDraft(null, id) }
            )
        }
        if (appended.isFailure) return MessagingOutcome.Err(MessagingError.StorageUnavailable)
        val message = created!!
        repository.appendEvent(MessagingEvent.MessageSent(id, message.id, me, now))
        MessagingOutcome.Ok(offerSendLocked(me, message))
    }

    /** Offers a message to the gateway if one is bound; otherwise it rests at AwaitingRemote. Returns the settled message. */
    private suspend fun offerSendLocked(me: AccountId, message: Message): SendResult {
        val now = clock.instant()
        val gw = gateway.orElse(null) ?: run {
            val waiting = message.copy(delivery = DeliveryState.AwaitingRemote)
            storeMessage(waiting)
            return SendResult.AwaitingRemote(waiting)
        }
        val op = SendOperation.SendMessage(message.operationId, message.conversationId, me, message.createdAt, message.id, message.body)
        val ack = runCatching { gw.send(op) }.getOrElse { SyncAck.Unavailable }
        val settled = when (ack) {
            is SyncAck.Accepted -> message.copy(delivery = DeliveryState.Sent(ack.serverCreatedAt), serverSequence = ack.serverSequence, serverCreatedAt = ack.serverCreatedAt)
            is SyncAck.Duplicate -> message.copy(delivery = DeliveryState.Sent(ack.serverCreatedAt ?: now), serverSequence = ack.serverSequence ?: message.serverSequence, serverCreatedAt = ack.serverCreatedAt ?: message.serverCreatedAt)
            is SyncAck.Rejected -> message.copy(delivery = DeliveryState.Failed(ack.reason, now))
            SyncAck.Unauthorized -> message.copy(delivery = DeliveryState.Failed(FailureReason.Unauthorized, now))
            SyncAck.Unavailable -> message.copy(delivery = DeliveryState.Failed(FailureReason.Unavailable, now))
        }
        storeMessage(settled)
        return when (val d = settled.delivery) {
            is DeliveryState.Failed -> SendResult.Failed(settled, d.reason)
            is DeliveryState.Sent, is DeliveryState.Delivered -> SendResult.Sent(settled)
            else -> SendResult.AwaitingRemote(settled)
        }
    }

    /** Explicit, bounded, foreground: only a failed-but-retryable send, only up to the policy. */
    suspend fun retry(me: AccountId, id: ConversationId, messageId: MessageId): MessagingOutcome<SendResult> = mutex.withLock {
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val conversation = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val record = repository.getConversation(id) ?: return MessagingOutcome.Err(MessagingError.MessageNotFound)
        val message = record.message(messageId) ?: return MessagingOutcome.Err(MessagingError.MessageNotFound)
        if (message.senderId != me) return MessagingOutcome.Err(MessagingError.Denied(DenialReason.NotTheSender))
        val decision = authorizeLocked(me, Action.SendMessage, conversation, reconcileLocked(index, conversation, clock.instant()))
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        val failure = message.delivery as? DeliveryState.Failed ?: return MessagingOutcome.Err(MessagingError.NothingToRetry)
        if (!failure.retryable) return MessagingOutcome.Err(MessagingError.NothingToRetry)
        if (!retry.canRetry(message.retryCount, failure)) return MessagingOutcome.Err(MessagingError.RetriesExhausted)
        val attempt = message.copy(retryCount = message.retryCount + 1, delivery = DeliveryState.LocalPending)
        MessagingOutcome.Ok(offerSendLocked(me, attempt))
    }

    /** Own, active message; a new revision locally and an edit in the outbox for the day a backend carries it. */
    suspend fun edit(me: AccountId, id: ConversationId, messageId: MessageId, raw: String): MessagingOutcome<Message> = mutex.withLock {
        val now = clock.instant()
        val body = when (val v = policy.validate(raw)) {
            is MessagePolicy.Result.Valid -> v.body
            else -> return MessagingOutcome.Err(MessagingError.InvalidBody(v))
        }
        val (conversation, message) = when (val ctx = messageContext(me, id, messageId, Action.EditOwnMessage)) {
            is MessagingOutcome.Ok -> ctx.value
            is MessagingOutcome.Err -> return ctx
        }
        if (message.isDeleted) return MessagingOutcome.Err(MessagingError.MessageNotFound)
        val edited = message.copy(body = body, revision = message.revision + 1, editedAt = now)
        val op = PendingOperation.Edit(newOperationId(), messageId, now, edited.revision, body)
        val written = runCatching { repository.updateConversation(id) { r -> r.replace(edited).copy(outbox = r.outbox + op) } }
        if (written.isFailure) return MessagingOutcome.Err(MessagingError.StorageUnavailable)
        offerFollowUpLocked(me, conversation, op)
        MessagingOutcome.Ok(edited)
    }

    /** Own message: a tombstone here at once, a request in the outbox for everyone else (docs/adr/0030). */
    suspend fun deleteForEveryone(me: AccountId, id: ConversationId, messageId: MessageId): MessagingOutcome<Message> = mutex.withLock {
        val now = clock.instant()
        val (conversation, message) = when (val ctx = messageContext(me, id, messageId, Action.DeleteOwnMessage)) {
            is MessagingOutcome.Ok -> ctx.value
            is MessagingOutcome.Err -> return ctx
        }
        if (message.isDeleted) return MessagingOutcome.Ok(message)
        val deleted = message.copy(state = MessageState.DeletedBySender(now), body = "", reactions = emptyList())
        val op = PendingOperation.DeleteForEveryone(newOperationId(), messageId, now)
        val written = runCatching {
            repository.updateConversation(id) { r ->
                r.replace(deleted).copy(outbox = r.outbox.filterNot { it.messageId == messageId && it is PendingOperation.Edit } + op)
            }
        }
        if (written.isFailure) return MessagingOutcome.Err(MessagingError.StorageUnavailable)
        offerFollowUpLocked(me, conversation, op)
        MessagingOutcome.Ok(deleted)
    }

    /** This account stops displaying the message. Nobody else's phone changes; nothing leaves this one. */
    suspend fun deleteForMe(me: AccountId, id: ConversationId, messageId: MessageId): MessagingOutcome<Unit> = mutex.withLock {
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val conversation = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val decision = authorizeLocked(me, Action.ViewConversation, conversation, reconcileLocked(index, conversation, clock.instant()))
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        if (repository.getConversation(id)?.message(messageId) == null) return MessagingOutcome.Err(MessagingError.MessageNotFound)
        val written = runCatching { repository.updateConversation(id) { r -> r.copy(hidden = r.hidden + messageId) } }
        if (written.isFailure) return MessagingOutcome.Err(MessagingError.StorageUnavailable)
        MessagingOutcome.Ok(Unit)
    }

    /** One reaction per person per message; null withdraws it. Only on a message this person may see. */
    suspend fun react(me: AccountId, id: ConversationId, messageId: MessageId, emoji: String?): MessagingOutcome<Message> = mutex.withLock {
        val now = clock.instant()
        val (conversation, message) = when (val ctx = messageContext(me, id, messageId, Action.ReactToMessage)) {
            is MessagingOutcome.Ok -> ctx.value
            is MessagingOutcome.Err -> return ctx
        }
        if (message.isDeleted) return MessagingOutcome.Err(MessagingError.MessageNotFound)
        val reactions = message.reactions.filterNot { it.accountId == me } + listOfNotNull(emoji?.let { Reaction(me, it, now) })
        val reacted = message.copy(reactions = reactions)
        val op = PendingOperation.React(newOperationId(), messageId, now, emoji)
        val written = runCatching {
            repository.updateConversation(id) { r -> r.replace(reacted).copy(outbox = r.outbox.filterNot { it.messageId == messageId && it is PendingOperation.React } + op) }
        }
        if (written.isFailure) return MessagingOutcome.Err(MessagingError.StorageUnavailable)
        offerFollowUpLocked(me, conversation, op)
        MessagingOutcome.Ok(reacted)
    }

    /**
     * The reconciled conversation and the message, once [action] is allowed for [me] on **that
     * message**, or the reason it is not.
     *
     * The message is read first and handed to the evaluator, so "is this mine?" is answered by the
     * rule on the stored sender rather than by a check after the fact here (docs/adr/0045). This
     * service no longer compares `senderId` to `me` anywhere: one place decides.
     */
    private suspend fun messageContext(
        me: AccountId,
        id: ConversationId,
        messageId: MessageId,
        action: Action
    ): MessagingOutcome<Pair<Conversation, Message>> {
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val c = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val reconciled = reconcileLocked(index, c, clock.instant())
        val conversation = reconciled.conversation(id)!!
        val record = repository.getConversation(id) ?: return MessagingOutcome.Err(MessagingError.MessageNotFound)
        // Only a message this person may see at all: a hidden or out-of-interval one is absent, not forbidden.
        val message = visibleLocked(me, reconciled, record).firstOrNull { it.id == messageId }
            ?: return MessagingOutcome.Err(MessagingError.MessageNotFound)
        val decision = authorizeMessageLocked(me, action, conversation, reconciled, message)
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        return MessagingOutcome.Ok(conversation to message)
    }

    private suspend fun offerFollowUpLocked(me: AccountId, conversation: Conversation, op: PendingOperation) {
        val gw = gateway.orElse(null) ?: return
        val now = clock.instant()
        val ack = runCatching { gw.send(SendOperation.FollowUp(op.operationId, conversation.id, me, op.createdAt, op)) }.getOrElse { SyncAck.Unavailable }
        val next: PendingOperation? = when (ack) {
            is SyncAck.Accepted, is SyncAck.Duplicate -> null
            is SyncAck.Rejected -> op.withDelivery(DeliveryState.Failed(ack.reason, now))
            SyncAck.Unauthorized -> op.withDelivery(DeliveryState.Failed(FailureReason.Unauthorized, now))
            SyncAck.Unavailable -> op.withDelivery(DeliveryState.Failed(FailureReason.Unavailable, now))
        }
        runCatching {
            repository.updateConversation(conversation.id) { r -> r.copy(outbox = r.outbox.filterNot { it.operationId == op.operationId } + listOfNotNull(next)) }
        }
    }

    private suspend fun storeMessage(message: Message) {
        runCatching { repository.updateConversation(message.conversationId) { r -> r.replace(message) } }
    }

    // ---- read state, drafts, organisation, labels -------------------------------------------------

    /** Monotonic: never moves back. Queues a read receipt only when the person opted in. */
    suspend fun markRead(me: AccountId, id: ConversationId, upToSequence: Long): MessagingOutcome<Unit> = mutex.withLock {
        val now = clock.instant()
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val conversation = index.conversation(id) ?: return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val decision = authorizeLocked(me, Action.ViewConversation, conversation, reconcileLocked(index, conversation, now))
        if (decision is Decision.Denied) return MessagingOutcome.Err(MessagingError.Denied(decision.reason))
        val current = index.readState(id)?.lastReadSequence ?: -1
        if (upToSequence <= current) return MessagingOutcome.Ok(Unit)
        write { it.withReadState(ConversationReadState(id, upToSequence, now)) }?.let { return it }
        if (index.preferences.shareReadReceipts) {
            val last = repository.getConversation(id)?.messages?.filter { it.localSequence <= upToSequence && it.senderId != me }?.maxByOrNull { it.localSequence }
            if (last != null) {
                val op = PendingOperation.ReadReceipt(newOperationId(), last.id, now)
                runCatching { repository.updateConversation(id) { r -> r.copy(outbox = r.outbox.filterNot { it is PendingOperation.ReadReceipt } + op) } }
                offerFollowUpLocked(me, conversation, op)
            }
        }
        MessagingOutcome.Ok(Unit)
    }

    /** Blank clears the draft. Over the hard maximum is refused rather than truncated. */
    suspend fun saveDraft(me: AccountId, id: ConversationId, text: String): MessagingOutcome<Unit> = mutex.withLock {
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        if (index.conversation(id) == null) return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        if (text.length > MessagePolicy.HARD_MAX_LENGTH) return MessagingOutcome.Err(MessagingError.InvalidBody(MessagePolicy.Result.TooLong(text.length, MessagePolicy.HARD_MAX_LENGTH)))
        val draft = text.takeIf { it.isNotBlank() }?.let { Draft(id, it, clock.instant()) }
        if (index.draft(id)?.text == draft?.text) return MessagingOutcome.Ok(Unit)
        write { it.withDraft(draft, id) }?.let { return it }
        MessagingOutcome.Ok(Unit)
    }

    suspend fun setOrganization(me: AccountId, id: ConversationId, transform: (ConversationOrganization) -> ConversationOrganization): MessagingOutcome<ConversationOrganization> = mutex.withLock {
        val index = boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        if (index.conversation(id) == null) return MessagingOutcome.Err(MessagingError.ConversationNotFound)
        val current = index.organization(id)
        var next = transform(current)
        if (next.pinned && !current.pinned) next = next.copy(pinOrder = (index.organization.filter { it.pinned }.maxOfOrNull { it.pinOrder } ?: 0) + 1)
        if (!next.pinned) next = next.copy(pinOrder = 0)
        write { it.withOrganization(next) }?.let { return it }
        MessagingOutcome.Ok(next)
    }

    suspend fun setPreferences(me: AccountId, transform: (MessagingPreferences) -> MessagingPreferences): MessagingOutcome<MessagingPreferences> = mutex.withLock {
        boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        var next: MessagingPreferences? = null
        write { it.copy(preferences = transform(it.preferences).also { p -> next = p }) }?.let { return it }
        MessagingOutcome.Ok(next!!)
    }

    /** "How I see this person": local, owner-scoped; blank clears. */
    suspend fun setLabel(me: AccountId, account: AccountId, label: String): MessagingOutcome<Unit> = mutex.withLock {
        boundIndex(me) ?: return MessagingOutcome.Err(notReady(me))
        val trimmed = label.trim()
        if (trimmed.length > PersonLabel.MAX_LENGTH) return MessagingOutcome.Err(MessagingError.InvalidBody(MessagePolicy.Result.TooLong(trimmed.length, PersonLabel.MAX_LENGTH)))
        val next = trimmed.takeIf { it.isNotEmpty() }?.let { PersonLabel(account, it, clock.instant()) }
        write { it.withLabel(next, account) }?.let { return it }
        MessagingOutcome.Ok(Unit)
    }

    // ---- remote ingestion (the only producer of MessageReceived) ---------------------------------

    /** Pulls from the gateway, if one is bound, and ingests. Foreground/manual only. */
    suspend fun pull(): Int {
        val gw = gateway.orElse(null) ?: return 0
        val cursor = mutex.withLock { repository.owner.value?.let { runCatching { repository.getIndex().cursor }.getOrNull() } }
        val batch = runCatching { gw.pull(cursor) }.getOrNull() ?: return 0
        val applied = ingest(batch)
        // The server just answered, so a send that failed only because it could not be reached is
        // worth offering again — up to the retry policy, and safe because the server dedupes by
        // message id. A send the server refused stays failed: retrying a refusal changes nothing.
        resendUnreachedLocked()
        return applied
    }

    private suspend fun resendUnreachedLocked() = mutex.withLock {
        val me = repository.owner.value ?: return@withLock
        val index = boundIndex(me) ?: return@withLock
        var offered = 0
        for (conversation in index.conversations) {
            if (offered >= MAX_AUTOMATIC_RESENDS) break
            val record = repository.getConversation(conversation.id) ?: continue
            val unreached = record.messages.filter { m ->
                val failed = m.delivery as? DeliveryState.Failed
                m.senderId == me && failed != null && failed.reason == FailureReason.Unavailable && retry.canRetry(m.retryCount, failed)
            }.sortedBy { it.localSequence }
            if (unreached.isEmpty()) continue
            if (authorizeLocked(me, Action.SendMessage, conversation, reconcileLocked(index, conversation, clock.instant())) is Decision.Denied) continue
            for (m in unreached) {
                if (offered >= MAX_AUTOMATIC_RESENDS) break
                offerSendLocked(me, m.copy(retryCount = m.retryCount + 1, delivery = DeliveryState.LocalPending))
                offered += 1
            }
        }
    }

    /**
     * Applies a batch from the backend, in its order. Each change is held to the same
     * rules as a local action: the conversation must be one this owner has, the owner's
     * membership must be active, a new message must be inside the interval, and a message
     * id already known is not ingested twice. Returns how many changes were applied.
     */
    suspend fun ingest(batch: RemoteBatch): Int = mutex.withLock {
        val me = repository.owner.value ?: return 0
        adoptLocked(me, batch.conversations)
        val index = boundIndex(me) ?: return 0
        var applied = 0
        val received = mutableListOf<MessageId>()
        for (change in batch.changes.sortedBy { it.serverSequence }) {
            val c = index.conversation(change.conversationId) ?: continue
            val current = repository.getIndex()
            val reconciled = reconcileLocked(current, c, clock.instant())
            val conversation = reconciled.conversation(c.id) ?: continue
            if (!authorizeLocked(me, Action.ViewConversation, conversation, reconciled).isAllowed) continue
            val membership = reconciled.membership(c.id, me)!!
            val record = repository.getConversation(c.id) ?: ConversationRecord.empty(c.id)
            val next: ConversationRecord? = when (change) {
                is RemoteChange.NewMessage -> when {
                    change.senderId == me && record.message(change.messageId) != null -> record.message(change.messageId)!!.let { mine ->
                        record.replace(mine.copy(serverSequence = change.serverSequence, serverCreatedAt = change.serverCreatedAt, delivery = if (mine.delivery.isSettled) mine.delivery else DeliveryState.Sent(change.serverCreatedAt)))
                    }
                    // Mine, but written on another device or before this one was signed in: history,
                    // already on the server, so it is Sent — and never a MessageReceived event.
                    change.senderId == me -> if (!membership.covers(change.serverCreatedAt)) null else record.append { seq ->
                        Message(change.messageId, c.id, me, change.serverCreatedAt, change.body, seq, change.operationId,
                            delivery = DeliveryState.Sent(change.serverCreatedAt), serverSequence = change.serverSequence, serverCreatedAt = change.serverCreatedAt)
                    }
                    record.message(change.messageId) != null -> null
                    !membership.covers(change.serverCreatedAt) -> null
                    else -> record.append { seq ->
                        Message(change.messageId, c.id, change.senderId, change.serverCreatedAt, change.body, seq, change.operationId,
                            delivery = DeliveryState.Delivered(change.serverCreatedAt), serverSequence = change.serverSequence, serverCreatedAt = change.serverCreatedAt)
                    }.also { received += change.messageId }
                }
                is RemoteChange.Edited -> record.message(change.messageId)?.takeIf { it.senderId != me && change.revision > it.revision && !it.isDeleted }
                    ?.let { m -> record.replace(m.copy(body = change.body, revision = change.revision, editedAt = change.serverCreatedAt)) }
                is RemoteChange.Deleted -> record.message(change.messageId)?.takeIf { !it.isDeleted }
                    ?.let { m -> record.replace(m.copy(state = MessageState.DeletedBySender(change.serverCreatedAt), body = "", reactions = emptyList())) }
                is RemoteChange.Reacted -> record.message(change.messageId)?.takeIf { change.accountId != me && !it.isDeleted }?.let { m ->
                    val reactions = m.reactions.filterNot { it.accountId == change.accountId } +
                        listOfNotNull(change.emoji?.takeIf { it in com.cirava.app.domain.messaging.ReactionPolicy.ALLOWED }?.let { Reaction(change.accountId, it, change.serverCreatedAt) })
                    record.replace(m.copy(reactions = reactions))
                }
                is RemoteChange.Read -> if (change.accountId == me) null else record.message(change.upToMessageId)?.let { upTo ->
                    record.copy(receipts = record.receipts.filterNot { it.accountId == change.accountId } + RemoteReadReceipt(change.accountId, upTo.localSequence, change.serverCreatedAt))
                }
                is RemoteChange.DeliveredToOthers -> record.message(change.messageId)?.takeIf { it.senderId == me }
                    ?.let { m -> record.replace(m.copy(delivery = DeliveryState.Delivered(change.serverCreatedAt))) }
            }
            if (next != null && next != record) {
                val written = runCatching { repository.updateConversation(c.id) { next } }
                if (written.isSuccess) applied += 1
            }
        }
        val held = repository.getIndex()
        val waiting = batch.conversations.any { rc -> rc.members.any { it.accountId == me } && held.conversation(rc.id) == null }
        if (!waiting) batch.nextCursor?.let { cursor -> runCatching { repository.updateIndex { it.copy(cursor = cursor) } } }
        received.forEach { messageId ->
            val change = batch.changes.filterIsInstance<RemoteChange.NewMessage>().first { it.messageId == messageId }
            repository.appendEvent(MessagingEvent.MessageReceived(change.conversationId, messageId, change.senderId, change.serverCreatedAt))
        }
        applied
    }

    /**
     * Conversations the server lists that this phone has never held — a fresh sign-in, a reinstall, a
     * second app — taken in under the server's id and with the server's membership intervals, so
     * history inside each interval can be ingested and nothing before it can (the join-forward rule
     * still applies, now with the server's dates). Adopting is not creating: no "conversation
     * started" event, because nobody started anything. A conversation already held, or a circle or
     * pair this phone already has a conversation for, is left alone.
     */
    private suspend fun adoptLocked(me: AccountId, listed: List<RemoteConversation>) {
        if (listed.isEmpty()) return
        val now = clock.instant()
        var index = boundIndex(me) ?: return
        val start = index
        for (rc in listed) {
            if (index.conversation(rc.id) != null) continue
            if (rc.members.none { it.accountId == me }) continue
            val lifecycle = rc.closedAt?.let { ConversationLifecycle.Closed(it) } ?: ConversationLifecycle.Active
            val conversation = Conversation(rc.id, rc.kind, rc.circleId, rc.createdBy, rc.createdAt, lifecycle)
            when (rc.kind) {
                ConversationKind.Circle -> {
                    val circleId = rc.circleId ?: continue
                    if (index.circleIndex.containsKey(circleId)) continue
                    // The circle itself arrives through circle sync; until it has, the next pull adopts this.
                    val circle = circles.getCircle(circleId) ?: continue
                    var next = index.withConversation(conversation).copy(circleIndex = index.circleIndex + (circleId to rc.id))
                    rc.members.forEach { next = next.withMembership(it) }
                    index = reconcileCircleLocked(next, conversation, circle, now)
                }
                ConversationKind.Direct -> {
                    val other = rc.members.firstOrNull { it.accountId != me }?.accountId ?: continue
                    val key = DirectPairKey.of(me, other)
                    if (index.directIndex.containsKey(key)) continue
                    var next = index.withConversation(conversation).copy(directIndex = index.directIndex + (key to rc.id))
                    rc.members.forEach { next = next.withMembership(it) }
                    index = next
                }
            }
        }
        if (index != start) write { index }
    }

    /** True when this build is connected to a server that carries messages (docs/adr/0045). */
    val syncsWithServer: Boolean get() = gateway.isPresent

    // ---- reconciliation (docs/adr/0027) ----------------------------------------------------------

    private suspend fun reconcileAllLocked(index: MessagingIndex, now: Instant): MessagingIndex {
        var current = index
        for (c in index.conversations) current = reconcileLocked(current, c, now)
        return current
    }

    /** Reconciles one conversation's membership with its relationship and persists the result if it changed. */
    private suspend fun reconcileLocked(index: MessagingIndex, conversation: Conversation, now: Instant): MessagingIndex {
        val next = when (conversation.kind) {
            ConversationKind.Circle -> {
                val circle = circles.getCircle(conversation.circleId!!)
                reconcileCircleLocked(index, conversation, circle, now)
            }
            ConversationKind.Direct -> reconcileDirectLocked(index, conversation, now)
        }
        if (next == index) return index
        val terminalNow = next.memberships.filter { it.conversationId == conversation.id && it.accountId == next.owner && it.state.isTerminal } -
            index.memberships.filter { it.conversationId == conversation.id && it.accountId == index.owner && it.state.isTerminal }.toSet()
        val written = runCatching { repository.updateIndex { next } }
        if (written.isFailure) return index
        if (terminalNow.isNotEmpty()) {
            // The owner lost access: the cached messages go with it (docs/adr/0027 B).
            runCatching { repository.deleteConversation(conversation.id) }
        }
        next.memberships.filter { it.conversationId == conversation.id && it.state == ConversationMembershipState.Removed && it.leftAt == now }
            .forEach { repository.appendEvent(MessagingEvent.ParticipantRemoved(conversation.id, it.accountId, now)) }
        return next
    }

    /**
     * Circle → conversation. Active circle members become active conversation members
     * with joinedAt = now (never earlier); a terminal circle membership ends the
     * conversation membership now; an inactive circle closes the conversation and ends
     * every membership.
     */
    private suspend fun reconcileCircleLocked(index: MessagingIndex, conversation: Conversation, circle: Circle?, now: Instant): MessagingIndex {
        var next = index
        val alive = circle != null && CircleLifecyclePolicy.isActive(circle, now)
        val circleMembers: List<Membership> = if (circle == null) emptyList() else circles.getMemberships(circle.id)
        val activeAccounts = if (alive) circleMembers.filter { it.state == MembershipState.Active }.map { it.accountId }.toSet() else emptySet()
        // End what should end.
        next.membershipsOf(conversation.id).filter { it.state == ConversationMembershipState.Active && it.accountId !in activeAccounts }.forEach { m ->
            next = next.withMembership(m.copy(state = ConversationMembershipState.Removed, leftAt = now))
            if (m.accountId == next.owner) next = next.withDraft(null, conversation.id)
        }
        // Start what should start: a new interval, from now.
        if (alive) {
            activeAccounts.forEach { account ->
                val existing = next.membership(conversation.id, account)
                if (existing == null || existing.state.isTerminal) {
                    next = next.withMembership(ConversationMembership(conversation.id, account, ConversationMembershipState.Active, now))
                }
            }
        }
        if (!alive && conversation.isActive) next = next.withConversation(conversation.copy(lifecycle = ConversationLifecycle.Closed(now)))
        return next
    }

    /** A direct conversation lives as long as the two people share an active circle as active members. */
    private suspend fun reconcileDirectLocked(index: MessagingIndex, conversation: Conversation, now: Instant): MessagingIndex {
        if (!conversation.isActive) return index
        val members = index.membershipsOf(conversation.id).filter { it.state == ConversationMembershipState.Active }
        if (members.size != 2) return index
        val (a, b) = members
        val stillShared = sharedActiveCircles(a.accountId, now).any { (_, actives) -> b.accountId in actives }
        if (stillShared) return index
        var next = index.withConversation(conversation.copy(lifecycle = ConversationLifecycle.Closed(now))).withDraft(null, conversation.id)
        members.forEach { m -> next = next.withMembership(m.copy(state = ConversationMembershipState.Removed, leftAt = now)) }
        return next.copy(directIndex = next.directIndex.filterValues { it != conversation.id })
    }

    // ---- helpers -------------------------------------------------------------------------------

    private suspend fun authorizeLocked(me: AccountId, action: Action, conversation: Conversation, index: MessagingIndex): Decision =
        authorizeLocked(me, action, conversation, index, Resource.ConversationResource(conversation.id, conversation.circleId))

    /**
     * An action on one message, decided on a resource that names the message and **who sent it**,
     * so ownership is the rule's answer rather than this service's (docs/adr/0045). The message is
     * therefore loaded before the question is asked, which is the right order: the facts the rule
     * needs come from storage, not from the caller's intent.
     */
    private suspend fun authorizeMessageLocked(me: AccountId, action: Action, conversation: Conversation, index: MessagingIndex, message: Message): Decision =
        authorizeLocked(
            me, action, conversation, index,
            Resource.MessageResource(conversation.id, conversation.circleId, message.id, message.senderId)
        )

    private suspend fun authorizeLocked(me: AccountId, action: Action, conversation: Conversation, index: MessagingIndex, resource: Resource): Decision {
        val now = clock.instant()
        val circle = conversation.circleId?.let { circles.getCircle(it) }
        val circleMembership = conversation.circleId?.let { circles.getMembership(it, me) }
        val context = AuthorizationContext(
            circle = circle, subjectMembership = circleMembership, now = now,
            conversation = conversation, conversationMembership = index.membership(conversation.id, me)
        )
        return PermissionEvaluator.evaluate(me, action, resource, context)
    }

    private suspend fun summaryLocked(me: AccountId, index: MessagingIndex, conversation: Conversation, now: Instant): ConversationSummary? {
        val membership = index.membership(conversation.id, me) ?: return null
        if (!authorizeLocked(me, Action.ViewConversation, conversation, index).isAllowed) return null
        val record = repository.getConversation(conversation.id) ?: ConversationRecord.empty(conversation.id)
        val visible = visibleLocked(me, index, record)
        val lastRead = index.readState(conversation.id)?.lastReadSequence ?: -1
        val unread = visible.count { it.senderId != me && it.localSequence > lastRead }
        val members = index.membershipsOf(conversation.id).filter { it.state == ConversationMembershipState.Active }
        val circleName = conversation.circleId?.let { circles.getCircle(it)?.displayName }
        val other = if (conversation.kind == ConversationKind.Direct) index.membershipsOf(conversation.id).map { it.accountId }.firstOrNull { it != me } else null
        return ConversationSummary(
            conversation, membership, other, conversation.circleId, circleName, members.size, visible.lastOrNull(), unread,
            index.organization(conversation.id), index.draft(conversation.id),
            hasFailedSend = visible.any { it.senderId == me && it.delivery is DeliveryState.Failed },
            hasPendingSend = visible.any { it.senderId == me && it.delivery.isOpen }
        )
    }

    /** Join-forward and delete-for-me, in local order. */
    private fun visibleLocked(me: AccountId, index: MessagingIndex, record: ConversationRecord): List<Message> {
        val membership = index.membership(record.conversationId, me) ?: return emptyList()
        return record.messages.filter { membership.covers(it.createdAt) && it.id !in record.hidden }.sortedBy { it.localSequence }
    }

    private val listOrder = compareBy<ConversationSummary>({ it.organization.archived }, { !it.organization.pinned }, { it.organization.pinOrder })
        .thenByDescending { it.lastMessage?.createdAt ?: it.conversation.createdAt }

    /** The index for [me], or null when the store is not bound to them or not usable. */
    private suspend fun boundIndex(me: AccountId): MessagingIndex? {
        if (repository.owner.value != me || repository.status.value != MessagingStoreStatus.Ready) return null
        return runCatching { repository.getIndex() }.getOrNull()
    }

    /** Why [boundIndex] answered nothing: not this person's store, or a store that cannot be trusted. */
    private fun notReady(me: AccountId): MessagingError =
        if (repository.owner.value != me) MessagingError.NotSignedIn else MessagingError.StorageUnavailable

    /** Null on success; the outcome to return on failure. */
    private suspend fun write(transform: (MessagingIndex) -> MessagingIndex): MessagingOutcome.Err? = try {
        repository.updateIndex(transform)
        null
    } catch (_: MessagingStorageException) {
        MessagingOutcome.Err(MessagingError.StorageUnavailable)
    }

    private fun newId() = ConversationId(UUID.randomUUID().toString())

    private companion object {
        /** Sends offered again after one successful pull, at most; the next pull takes the rest. */
        const val MAX_AUTOMATIC_RESENDS = 20
    }
    private fun newMessageId() = MessageId(UUID.randomUUID().toString())
    private fun newOperationId() = OperationId(UUID.randomUUID().toString())
}
