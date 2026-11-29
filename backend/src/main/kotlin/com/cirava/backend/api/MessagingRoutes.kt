package com.cirava.backend.api

import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.backend.messaging.ConversationView
import com.cirava.backend.messaging.HistoryPage
import com.cirava.backend.messaging.MemberRow
import com.cirava.backend.messaging.MessageRow
import com.cirava.backend.messaging.MessagingFailure
import com.cirava.backend.messaging.MessagingOutcome
import com.cirava.backend.messaging.ReactionRow
import com.cirava.backend.messaging.SyncPage
import com.cirava.contract.v1.AcknowledgeRequest
import com.cirava.contract.v1.AcknowledgementDto
import com.cirava.contract.v1.CircleReasons
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.ConversationDto
import com.cirava.contract.v1.ConversationMemberDto
import com.cirava.contract.v1.ConversationSyncPage
import com.cirava.contract.v1.ConversationsResponse
import com.cirava.contract.v1.EditMessageRequest
import com.cirava.contract.v1.MarkReadRequest
import com.cirava.contract.v1.MessageDeletionDto
import com.cirava.contract.v1.MessageDto
import com.cirava.contract.v1.MessageEditDto
import com.cirava.contract.v1.MessageResponse
import com.cirava.contract.v1.MessagesPage
import com.cirava.contract.v1.MessagingChangeKinds
import com.cirava.contract.v1.MessagingLimits
import com.cirava.contract.v1.MessagingReasons
import com.cirava.contract.v1.ReactRequest
import com.cirava.contract.v1.ReactionChangeDto
import com.cirava.contract.v1.ReactionDto
import com.cirava.contract.v1.ReadPositionDto
import com.cirava.contract.v1.SendMessageRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Messaging routes (docs/adr/0045).
 *
 * Everything is authenticated, rate-limited per account, and bounded: there is no call that returns
 * a conversation whole. History is a cursor-paged window and catch-up is a cursor-paged change log,
 * because an endpoint that can be asked for everything eventually is, and that is the request which
 * gets slow and expensive first.
 *
 * **The wire speaks the client's own message ids, scoped by conversation.** The server keeps an id
 * of its own and never sends it: the app's `MessageId` is the id the sending device generated, the
 * domain says a backend "may add its own id beside it, never instead", and a route keyed on the
 * server's id would force every phone to learn a second name for something it already named. Client
 * ids are unique per conversation, which is exactly why every message route lives under one.
 *
 * **Nothing here logs a request or response body.** A message's words are the family's own; the
 * access log carries a path, a status and a request id.
 *
 * A conversation somebody may not see is **absent**, not forbidden. A 403 on an id still confirms
 * that the id exists, and for a direct conversation that is a disclosure about two people.
 */
fun Route.messagingRoutes(backend: Backend) {
    val sessions = backend.sessions
    val limiter = backend.rateLimiter
    val messaging = backend.messaging
    val hub = backend.realtime

    // Reasoned from ordinary use rather than picked: a busy family thread is a few messages a
    // minute, and a device catching up after a day reads pages rather than writing them.
    val sendPolicy = RateLimitPolicy("messaging-send", 300, Duration.ofMinutes(10))
    val writePolicy = RateLimitPolicy("messaging-write", 600, Duration.ofMinutes(10))
    val readPolicy = RateLimitPolicy("messaging-read", 600, Duration.ofMinutes(10))
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }

    authenticated(sessions) {
        rateLimited(limiter, readPolicy, bySubject) {
            get("/conversations") {
                val actor = call.actor
                val views = messaging.conversations(actor.accountId)
                call.respond(ConversationsResponse(views.map { it.toDto(actor.accountId) }, backend.clock.instant()))
            }
        }

        rateLimited(limiter, writePolicy, bySubject) {
            /** The circle's one conversation, created on first ask. Idempotent by nature. */
            post("/circles/{circleId}/conversation") {
                val actor = call.actor
                val circleId = uuid(call.parameters["circleId"])
                    ?: throw ApiException(ErrorCode.NotFound, "There is no such circle.", reason = CircleReasons.CIRCLE_NOT_FOUND)
                val view = messaging.openCircleConversation(actor.accountId, circleId).unwrap()
                call.respond(ConversationResponseBody(view.toDto(actor.accountId), backend.clock.instant()))
            }

            /** The direct conversation with one person, created on first ask. */
            post("/conversations/direct/{accountId}") {
                val actor = call.actor
                val other = uuid(call.parameters["accountId"])
                    ?: throw ApiException(ErrorCode.NotFound, "There is no such person.", reason = CircleReasons.MEMBERSHIP_NOT_FOUND)
                val view = messaging.startDirect(actor.accountId, other).unwrap()
                call.respond(ConversationResponseBody(view.toDto(actor.accountId), backend.clock.instant()))
            }
        }

        route("/conversations/{conversationId}") {
            rateLimited(limiter, readPolicy, bySubject) {
                get {
                    val actor = call.actor
                    val view = messaging.conversation(actor.accountId, conversationParam(call)).unwrap()
                    call.respond(ConversationResponseBody(view.toDto(actor.accountId), backend.clock.instant()))
                }

                /** One page of history, newest first. `before` is the sequence to read above. */
                get("/messages") {
                    val actor = call.actor
                    val id = conversationParam(call)
                    val page = messaging.history(
                        actor.accountId, id, longParam(call, "before"),
                        intParam(call, "limit") ?: MessagingLimits.DEFAULT_HISTORY_PAGE
                    ).unwrap()
                    call.respond(page.toDto(id, backend.clock.instant()))
                }

                /**
                 * Everything after a cursor: the authoritative catch-up. A device that missed a
                 * realtime frame, or was never connected at all, recovers by exactly this call.
                 */
                get("/sync") {
                    val actor = call.actor
                    val id = conversationParam(call)
                    val page = messaging.sync(
                        actor.accountId, id, longParam(call, "after") ?: 0L,
                        intParam(call, "limit") ?: MessagingLimits.DEFAULT_SYNC_PAGE
                    ).unwrap()
                    call.respond(page.toDto(id, actor.accountId, backend.clock.instant()))
                }
            }

            rateLimited(limiter, sendPolicy, bySubject) {
                post("/messages") {
                    val actor = call.actor
                    backend.requireTerms(actor.accountId)
                    val id = conversationParam(call)
                    val request = decode(SendMessageRequest.serializer(), call.receiveText())
                    val clientMessageId = uuid(request.clientMessageId)
                        ?: throw ApiException(ErrorCode.ValidationFailed, "A message id is a UUID.", reason = MessagingReasons.MALFORMED)
                    val operationId = uuid(request.operationId)
                        ?: throw ApiException(ErrorCode.ValidationFailed, "An operation id is a UUID.", reason = MessagingReasons.MALFORMED)
                    val result = messaging.send(
                        actor.accountId, id, clientMessageId, operationId, request.body, request.clientCreatedAt
                    ).unwrap()
                    // A retry is answered 200 with the message that already exists; only a message
                    // that was actually created is a 201.
                    // A realtime frame is a nudge and not the delivery: it carries the kind, the
                    // sequence and the id, and the phone then reads the message through the
                    // authorized endpoint. A duplicate wakes nobody - they already have it.
                    hub.publishMessaging(id, result.recipients, MessagingChangeKinds.MESSAGE, result.value.message.sequence, result.value.message.clientMessageId.toString())
                    val status = if (result.value.duplicate) HttpStatusCode.OK else HttpStatusCode.Created
                    call.respond(
                        status,
                        MessageResponse(result.value.message.toDto(emptyList(), acknowledged = false), result.value.duplicate, backend.clock.instant())
                    )
                }
            }

            rateLimited(limiter, writePolicy, bySubject) {
                /** "I have read up to here." Idempotent, monotonic, and private unless shared. */
                post("/read") {
                    val actor = call.actor
                    val id = conversationParam(call)
                    val request = decode(MarkReadRequest.serializer(), call.receiveText())
                    val upTo = uuid(request.upToMessageId)
                        ?: throw ApiException(ErrorCode.ValidationFailed, "A message id is a UUID.", reason = MessagingReasons.MALFORMED)
                    val read = messaging.markRead(actor.accountId, id, upTo, request.share).unwrap()
                    hub.publishMessaging(id, read.recipients, MessagingChangeKinds.READ, 0, request.upToMessageId)
                    call.respond(HttpStatusCode.NoContent)
                }

                /** "These reached this device." The only thing that produces Delivered. */
                post("/acknowledge") {
                    val actor = call.actor
                    val id = conversationParam(call)
                    val request = decode(AcknowledgeRequest.serializer(), call.receiveText())
                    val acked = messaging.acknowledge(actor.accountId, id, request.messageIds.mapNotNull { uuid(it) }).unwrap()
                    // Only the senders, because only they have anything to learn from it.
                    hub.publishMessaging(id, acked.recipients, MessagingChangeKinds.ACKNOWLEDGEMENT, 0, id.toString())
                    call.respond(HttpStatusCode.NoContent)
                }

                /** Leaving is the person's own act, and works in a closed conversation too. */
                delete("/membership") {
                    val actor = call.actor
                    val left = messaging.leave(actor.accountId, conversationParam(call)).unwrap()
                    hub.publishMessaging(left.conversationId, left.recipients, MessagingChangeKinds.MEMBERSHIP, 0, actor.accountId.toString())
                    call.respond(HttpStatusCode.NoContent)
                }

                route("/messages/{messageId}") {
                    post {
                        val actor = call.actor
                        backend.requireTerms(actor.accountId)
                        val id = conversationParam(call)
                        val request = decode(EditMessageRequest.serializer(), call.receiveText())
                        val messageId = messageParam(call)
                        val result = messaging.edit(actor.accountId, id, messageId, request.ifRevision, request.body).unwrap()
                        hub.publishMessaging(id, result.recipients, MessagingChangeKinds.EDIT, result.value.sequence, messageId.toString())
                        call.respond(MessageResponse(result.value.toDto(emptyList(), acknowledged = false), false, backend.clock.instant()))
                    }

                    delete {
                        val actor = call.actor
                        val id = conversationParam(call)
                        val messageId = messageParam(call)
                        val result = messaging.deleteForEveryone(actor.accountId, id, messageId).unwrap()
                        hub.publishMessaging(id, result.recipients, MessagingChangeKinds.DELETION, result.value.sequence, messageId.toString())
                        call.respond(MessageResponse(result.value.toDto(emptyList(), acknowledged = false), false, backend.clock.instant()))
                    }

                    post("/reactions") {
                        val actor = call.actor
                        backend.requireTerms(actor.accountId)
                        val id = conversationParam(call)
                        val request = decode(ReactRequest.serializer(), call.receiveText())
                        val messageId = messageParam(call)
                        val reacted = messaging.react(actor.accountId, id, messageId, request.emoji).unwrap()
                        hub.publishMessaging(id, reacted.recipients, MessagingChangeKinds.REACTION, reacted.value.sequence, messageId.toString())
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }
        }
    }
}

// `ConversationResponseBody` moved to `com.cirava.contract.v1`. It is the response shape of two
// public endpoints, and defining it only in the backend meant the Android client could not decode
// what the server sent — which is part of how `openCircleConversation` came to be missing from the
// client at all. One definition, both sides.

// ---- parameters --------------------------------------------------------------------------------

private fun conversationParam(call: ApplicationCall): UUID =
    uuid(call.parameters["conversationId"])
        ?: throw ApiException(ErrorCode.NotFound, "That conversation isn't here.", reason = MessagingReasons.CONVERSATION_NOT_FOUND)

private fun messageParam(call: ApplicationCall): UUID =
    uuid(call.parameters["messageId"])
        ?: throw ApiException(ErrorCode.NotFound, "That message isn't here.", reason = MessagingReasons.MESSAGE_NOT_FOUND)

private fun longParam(call: ApplicationCall, name: String): Long? =
    call.request.queryParameters[name]?.let { runCatching { it.toLong() }.getOrNull() }

private fun intParam(call: ApplicationCall, name: String): Int? =
    call.request.queryParameters[name]?.let { runCatching { it.toInt() }.getOrNull() }

private fun uuid(s: String?): UUID? = s?.let { runCatching { UUID.fromString(it) }.getOrNull() }

// ---- outcome mapping ---------------------------------------------------------------------------

private fun <T> MessagingOutcome<T>.unwrap(): T = when (this) {
    is MessagingOutcome.Ok -> value
    is MessagingOutcome.Err -> throw when (val f = failure) {
        is MessagingFailure.NotFound -> ApiException(ErrorCode.NotFound, "That isn't here.", reason = f.reason)
        is MessagingFailure.Invalid -> ApiException(ErrorCode.ValidationFailed, f.message, reason = f.reason)
        is MessagingFailure.Denied -> ApiException(ErrorCode.Forbidden, "You can't do that here.", reason = f.reason)
        is MessagingFailure.Conflict -> ApiException(
            ErrorCode.Conflict,
            "Somebody else changed this while you were looking at it. Open it again to see their version.",
            reason = f.reason
        )
    }
}

// ---- wire mapping ------------------------------------------------------------------------------

private fun ConversationView.toDto(me: UUID): ConversationDto {
    val c = conversation
    return ConversationDto(
        conversationId = c.id.value,
        kind = c.kind.name,
        circleId = c.circleId?.value,
        createdBy = c.createdBy.value,
        createdAt = c.createdAt,
        lifecycle = if (c.isActive) "Active" else "Closed",
        closedAt = (c.lifecycle as? ConversationLifecycle.Closed)?.at,
        lastSequence = lastSequence,
        members = members.map { it.toDto(me) },
        myLastReadMessageId = myLastReadMessageId?.toString()
    )
}

/**
 * A member as this reader may see them.
 *
 * Somebody else's read position appears only where they chose to share it; the reader's own is
 * always their own. That is why [me] is a parameter rather than a convenience: from outside, "has
 * not read it" and "is not telling you" look identical, and they are meant to.
 */
private fun MemberRow.toDto(me: UUID): ConversationMemberDto {
    val mine = membership.accountId.value == me.toString()
    return ConversationMemberDto(
        accountId = membership.accountId.value,
        state = membership.state.name,
        joinedAt = membership.joinedAt,
        leftAt = membership.leftAt,
        lastReadMessageId = if (mine || shareReadReceipts) lastReadClientMessageId?.toString() else null
    )
}

/** The client's own id is the message's name on the wire; the server's stays on the server. */
private fun MessageRow.toDto(reactions: List<ReactionRow>, acknowledged: Boolean) = MessageDto(
    messageId = clientMessageId.toString(),
    conversationId = conversationId.toString(),
    senderId = senderId.toString(),
    sequence = sequence,
    body = body,
    createdAt = createdAt,
    clientCreatedAt = clientCreatedAt,
    revision = revision,
    editedAt = editedAt,
    deletedAt = deletedAt,
    reactions = reactions.map { ReactionDto(it.accountId.toString(), it.emoji, it.createdAt) },
    acknowledged = acknowledged
)

private fun HistoryPage.toDto(conversationId: UUID, serverTime: Instant) = MessagesPage(
    conversationId = conversationId.toString(),
    messages = messages.map { it.toDto(reactions[it.id].orEmpty(), it.id in acknowledged) },
    olderCursor = olderCursor?.toString(),
    serverTime = serverTime
)

/**
 * The change log, hydrated into the kinds the app's own `RemoteChange` already speaks.
 *
 * Each list carries the sequence the server assigned, and the client interleaves them by it — which
 * is what its `ingest` already does. A change about something this reader may not see was dropped
 * before it reached here, so nothing is filtered on the phone.
 */
private fun SyncPage.toDto(conversationId: UUID, me: UUID, serverTime: Instant): ConversationSyncPage {
    val byId = messages
    fun of(kind: String) = changes.filter { it.kind == kind }
    return ConversationSyncPage(
        conversationId = conversationId.toString(),
        messages = of(MessagingChangeKinds.MESSAGE).mapNotNull { ch ->
            byId[ch.messageId]?.let { it.toDto(reactions[it.id].orEmpty(), it.id in acknowledged) }
        },
        edits = of(MessagingChangeKinds.EDIT).mapNotNull { ch ->
            val m = byId[ch.messageId] ?: return@mapNotNull null
            val editedAt = m.editedAt ?: return@mapNotNull null
            MessageEditDto(m.clientMessageId.toString(), ch.sequence, m.revision, m.body, editedAt)
        },
        deletions = of(MessagingChangeKinds.DELETION).mapNotNull { ch ->
            val m = byId[ch.messageId] ?: return@mapNotNull null
            val deletedAt = m.deletedAt ?: return@mapNotNull null
            MessageDeletionDto(m.clientMessageId.toString(), ch.sequence, deletedAt)
        },
        reactions = of(MessagingChangeKinds.REACTION).mapNotNull { ch ->
            val m = byId[ch.messageId] ?: return@mapNotNull null
            val who = ch.accountId ?: return@mapNotNull null
            // No row means withdrawn, and a null emoji is how the client learns that.
            val emoji = reactions[m.id].orEmpty().firstOrNull { it.accountId == who }?.emoji
            ReactionChangeDto(m.clientMessageId.toString(), ch.sequence, who.toString(), emoji, ch.at)
        },
        // A read position is only ever sent for somebody who chose to share it; the reader's own
        // position travels on the conversation itself, not as somebody else's receipt.
        reads = of(MessagingChangeKinds.READ).mapNotNull { ch ->
            val who = ch.accountId ?: return@mapNotNull null
            if (who == me) return@mapNotNull null
            val member = members.firstOrNull { it.membership.accountId.value == who.toString() } ?: return@mapNotNull null
            if (!member.shareReadReceipts) return@mapNotNull null
            val m = byId[ch.messageId] ?: return@mapNotNull null
            ReadPositionDto(who.toString(), ch.sequence, m.clientMessageId.toString(), ch.at)
        },
        acknowledgements = of(MessagingChangeKinds.ACKNOWLEDGEMENT).mapNotNull { ch ->
            val m = byId[ch.messageId] ?: return@mapNotNull null
            val who = ch.accountId ?: return@mapNotNull null
            AcknowledgementDto(m.clientMessageId.toString(), ch.sequence, who.toString(), ch.at)
        },
        memberships = of(MessagingChangeKinds.MEMBERSHIP).mapNotNull { ch ->
            members.firstOrNull { it.membership.accountId.value == ch.accountId?.toString() }?.toDto(me)
        },
        nextCursor = nextCursor?.toString(),
        hasMore = hasMore,
        serverTime = serverTime
    )
}

private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = try {
    json.decodeFromString(serializer, body)
} catch (e: kotlinx.serialization.SerializationException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
} catch (e: IllegalArgumentException) {
    throw ApiException(ErrorCode.ValidationFailed, "The request body is not valid.")
}
