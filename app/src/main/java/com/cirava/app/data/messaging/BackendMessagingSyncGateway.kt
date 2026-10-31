package com.cirava.app.data.messaging

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.messaging.ConversationHandle
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.MessagingError
import com.cirava.app.domain.messaging.RemoteConversation
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.messaging.FailureReason
import com.cirava.app.domain.messaging.MessageId
import com.cirava.app.domain.messaging.MessagingSyncCursor
import com.cirava.app.domain.messaging.MessagingSyncGateway
import com.cirava.app.domain.messaging.OperationId
import com.cirava.app.domain.messaging.PendingOperation
import com.cirava.app.domain.messaging.RemoteBatch
import com.cirava.app.domain.messaging.RemoteChange
import com.cirava.app.domain.messaging.SendOperation
import com.cirava.app.domain.messaging.SyncAck
import com.cirava.contract.v1.AcknowledgeRequest
import com.cirava.contract.v1.ConversationResponseBody
import com.cirava.contract.v1.ConversationSyncPage
import com.cirava.contract.v1.ConversationsResponse
import com.cirava.contract.v1.EditMessageRequest
import com.cirava.contract.v1.MarkReadRequest
import com.cirava.contract.v1.MessageResponse
import com.cirava.contract.v1.MessagingLimits
import com.cirava.contract.v1.ReactRequest
import com.cirava.contract.v1.SendMessageRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Messaging through Cirava's backend (docs/adr/0045). The implementation the Phase 10 boundary was
 * left waiting for: it carries this phone's operations out, and other people's changes in, with the
 * server's identifiers, sequence and time.
 *
 * **The cursor is a composite, and that is this class's business rather than the domain's.** The
 * server pages one conversation at a time, because a change log per conversation is what makes the
 * ordering meaningful; the app holds a single opaque `MessagingSyncCursor`. The domain always said
 * the cursor is *"opaque to the client; the backend defines it"*, and this gateway is the backend's
 * representative on the device, so it encodes every conversation's position into that one string and
 * takes them apart again on the next pull. Nothing above here has to know.
 *
 * **Nothing here decides anything.** A refusal is reported as the reason the server gave; an
 * unreachable server is [SyncAck.Unavailable] and never a failure of the operation itself. A message
 * moves forward in its delivery state only on a real answer.
 */
class BackendMessagingSyncGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : MessagingSyncGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    // ---- outward -----------------------------------------------------------------------------------

    override suspend fun send(operation: SendOperation): SyncAck = when (operation) {
        is SendOperation.SendMessage -> sendMessage(operation)
        is SendOperation.FollowUp -> followUp(operation)
    }

    private suspend fun sendMessage(op: SendOperation.SendMessage): SyncAck {
        val body = SendMessageRequest(
            clientMessageId = op.messageId.value,
            operationId = op.operationId.value,
            body = op.body,
            clientCreatedAt = op.clientCreatedAt
        )
        return ack(MessageResponse.serializer(), "/v1/conversations/${op.conversationId.value}/messages", SendMessageRequest.serializer(), body) { r ->
            // The server says which it was, so a retry is reported as the duplicate it is rather
            // than as a second acceptance.
            if (r.duplicate) {
                SyncAck.Duplicate(r.message.sequence, r.message.createdAt)
            } else {
                SyncAck.Accepted(serverMessageId = null, serverSequence = r.message.sequence, serverCreatedAt = r.message.createdAt)
            }
        }
    }

    /**
     * An edit, a deletion, a reaction or a read receipt. Each is idempotent on the server, so a
     * replayed queue entry is applied once however many times it is offered.
     */
    private suspend fun followUp(op: SendOperation.FollowUp): SyncAck {
        val conversation = op.conversationId.value
        val message = op.operation.messageId.value
        return when (val inner = op.operation) {
            is PendingOperation.Edit -> ack(
                MessageResponse.serializer(), "/v1/conversations/$conversation/messages/$message",
                EditMessageRequest.serializer(),
                // The revision this device was editing from, minus its own optimistic bump: the
                // server compares against what was there, not against what the phone hoped for.
                EditMessageRequest(op.operationId.value, inner.body, (inner.revision - 1).coerceAtLeast(0))
            ) { r -> SyncAck.Accepted(null, r.message.sequence, r.message.createdAt) }

            is PendingOperation.DeleteForEveryone -> acknowledgeOnly { access ->
                client.delete(url("/v1/conversations/$conversation/messages/$message")) { bearer(access) }
            }

            is PendingOperation.React -> acknowledgeOnly { access ->
                client.post(url("/v1/conversations/$conversation/messages/$message/reactions")) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(ReactRequest.serializer(), ReactRequest(op.operationId.value, inner.emoji)))
                }
            }

            is PendingOperation.ReadReceipt -> acknowledgeOnly { access ->
                client.post(url("/v1/conversations/$conversation/read")) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(MarkReadRequest.serializer(), MarkReadRequest(op.operationId.value, message, share = true)))
                }
            }
        }
    }

    /**
     * Tells the server these messages reached this device. **The only thing that produces
     * Delivered**, anywhere in the product.
     *
     * Grouped per conversation because that is how the server scopes them, and batched because a
     * device catching up after a day has a backlog rather than one message.
     */
    override suspend fun acknowledge(messageIds: Set<MessageId>) {
        if (messageIds.isEmpty()) return
        val byConversation = conversationsOf(messageIds)
        for ((conversation, ids) in byConversation) {
            ids.chunked(MessagingLimits.MAX_ACKNOWLEDGE).forEach { chunk ->
                session.withAccess { access ->
                    val response = runCatching {
                        client.post(url("/v1/conversations/${conversation.value}/acknowledge")) {
                            bearer(access); contentType(ContentType.Application.Json)
                            setBody(json.encodeToString(AcknowledgeRequest.serializer(), AcknowledgeRequest(chunk.map { it.value })))
                        }
                    }.getOrNull() ?: return@withAccess ApiResult.Unreachable(IllegalStateException("unreachable"))
                    ApiResult.Ok(response.status.isSuccess())
                }
            }
        }
    }

    // ---- inward ------------------------------------------------------------------------------------

    /**
     * Everything that happened elsewhere since [cursor].
     *
     * Lists the conversations this account may see, then pages each one from its own position. A
     * conversation the cursor has never heard of starts at zero, which is how a phone that signs in
     * fresh, or one that has just been added to a circle, gets what it is entitled to and no more —
     * the server applies the join-forward boundary, so "from zero" is not "from the beginning of
     * time".
     */
    override suspend fun pull(cursor: MessagingSyncCursor?): RemoteBatch {
        val positions = Positions.decode(cursor)
        val conversations = listConversations() ?: return RemoteBatch(emptyList(), cursor)
        val listed = conversations.map { it.conversationId }
        val changes = mutableListOf<RemoteChange>()
        val next = Positions()
        var more = false
        for (conversation in listed) {
            val id = ConversationId(conversation)
            val from = positions.of(id)
            val page = syncPage(id, from)
            if (page == null) {
                // Unreachable or refused: keep the position we had, so nothing is skipped when the
                // next pull succeeds.
                next.set(id, from)
                continue
            }
            changes += page.toChanges(id)
            next.set(id, page.nextCursor?.toLongOrNull() ?: from)
            if (page.hasMore) more = true
        }
        // A cursor that reports more is still returned: the caller pulls again rather than the
        // gateway looping here and holding a transaction of its own open indefinitely.
        return RemoteBatch(changes.sortedBy { it.serverSequence }, next.encode(more), conversations.mapNotNull { it.toRemote() })
    }

    private suspend fun listConversations(): List<com.cirava.contract.v1.ConversationDto>? = call(ConversationsResponse.serializer(), { access ->
        client.get(url("/v1/conversations")) { bearer(access) }
    }) { it.conversations }

    /** The server's listing as the domain's; a row this build cannot read is skipped, never guessed. */
    private fun com.cirava.contract.v1.ConversationDto.toRemote(): RemoteConversation? = runCatching {
        val id = ConversationId(conversationId)
        RemoteConversation(
            id = id,
            kind = if (kind == com.cirava.contract.v1.ConversationKinds.CIRCLE) com.cirava.app.domain.messaging.ConversationKind.Circle else com.cirava.app.domain.messaging.ConversationKind.Direct,
            circleId = circleId?.let { CircleId(it) },
            createdBy = AccountId(createdBy),
            createdAt = createdAt,
            closedAt = closedAt,
            members = members.map { m ->
                val state = when (m.state) {
                    com.cirava.contract.v1.ConversationMemberStates.ACTIVE -> com.cirava.app.domain.messaging.ConversationMembershipState.Active
                    com.cirava.contract.v1.ConversationMemberStates.LEFT -> com.cirava.app.domain.messaging.ConversationMembershipState.Left
                    else -> com.cirava.app.domain.messaging.ConversationMembershipState.Removed
                }
                com.cirava.app.domain.messaging.ConversationMembership(id, AccountId(m.accountId), state, m.joinedAt, if (state.isTerminal) (m.leftAt ?: m.joinedAt) else null)
            }
        )
    }.getOrNull()

    private suspend fun syncPage(id: ConversationId, after: Long): ConversationSyncPage? =
        call(ConversationSyncPage.serializer(), { access ->
            client.get(url("/v1/conversations/${id.value}/sync?after=$after&limit=${MessagingLimits.DEFAULT_SYNC_PAGE}")) { bearer(access) }
        }) { it }

    /**
     * The wire's page as the changes the app already speaks.
     *
     * Every entry carries the sequence the server gave it, and the caller sorts by that — which is
     * what `MessagingService.ingest` does, so the two halves agree about order without either
     * having to trust a timestamp.
     */
    private fun ConversationSyncPage.toChanges(id: ConversationId): List<RemoteChange> {
        val out = mutableListOf<RemoteChange>()
        messages.forEach { m ->
            runCatching {
                out += RemoteChange.NewMessage(
                    conversationId = id, serverSequence = m.sequence, serverCreatedAt = m.createdAt,
                    messageId = MessageId(m.messageId),
                    // The operation id of a message from somebody else is not ours to know; the id
                    // it was sent under is the message's own, which is what dedupe uses.
                    operationId = OperationId(m.messageId),
                    senderId = AccountId(m.senderId), body = m.body
                )
            }
        }
        edits.forEach { e ->
            runCatching { out += RemoteChange.Edited(id, e.sequence, e.editedAt, MessageId(e.messageId), e.revision, e.body) }
        }
        deletions.forEach { d ->
            runCatching { out += RemoteChange.Deleted(id, d.sequence, d.deletedAt, MessageId(d.messageId)) }
        }
        reactions.forEach { r ->
            runCatching { out += RemoteChange.Reacted(id, r.sequence, r.at, MessageId(r.messageId), AccountId(r.accountId), r.emoji) }
        }
        reads.forEach { r ->
            runCatching { out += RemoteChange.Read(id, r.sequence, r.at, AccountId(r.accountId), MessageId(r.upToMessageId)) }
        }
        acknowledgements.forEach { a ->
            runCatching { out += RemoteChange.DeliveredToOthers(id, a.sequence, a.at, MessageId(a.messageId)) }
        }
        return out
    }

    /**
     * Where each conversation's paging had reached, packed into the one opaque cursor the app keeps.
     *
     * The format is deliberately dull — `id:sequence` pairs separated by semicolons — because it is
     * never parsed by anything but this class and never shown to anybody. Unreadable input decodes
     * to "nothing known", which costs one extra page and cannot lose a change.
     */
    private class Positions {
        private val at = LinkedHashMap<String, Long>()

        fun of(id: ConversationId): Long = at[id.value] ?: 0L
        fun set(id: ConversationId, sequence: Long) { at[id.value] = sequence }

        fun encode(hasMore: Boolean): MessagingSyncCursor {
            val packed = at.entries
                .take(MessagingLimits.MAX_CONVERSATIONS_PER_ACCOUNT)
                .joinToString(";") { "${it.key}:${it.value}" }
            return MessagingSyncCursor(if (hasMore) "$MORE$packed" else packed)
        }

        companion object {
            /** A marker the caller never inspects; it exists so `hasMore` survives a round trip. */
            private const val MORE = "+"

            fun decode(cursor: MessagingSyncCursor?): Positions {
                val positions = Positions()
                val raw = cursor?.value?.removePrefix(MORE) ?: return positions
                raw.split(';').filter { it.isNotBlank() }.forEach { pair ->
                    val id = pair.substringBeforeLast(':')
                    val sequence = pair.substringAfterLast(':').toLongOrNull()
                    if (id.isNotBlank() && sequence != null) positions.at[id] = sequence
                }
                return positions
            }
        }
    }

    /**
     * Which conversation each message belongs to.
     *
     * The gateway is handed bare message ids by the boundary, and the server scopes acknowledgement
     * by conversation, so the mapping has to come from somewhere. Asking the server is the honest
     * source: the phone's cache might not hold a message it has only just received.
     */
    private suspend fun conversationsOf(messageIds: Set<MessageId>): Map<ConversationId, List<MessageId>> {
        val conversations = listConversations() ?: return emptyMap()
        val out = mutableMapOf<ConversationId, MutableList<MessageId>>()
        val wanted = messageIds.map { it.value }.toMutableSet()
        for (raw in conversations) {
            if (wanted.isEmpty()) break
            val id = ConversationId(raw.conversationId)
            val page = syncPage(id, 0) ?: continue
            val here = page.messages.map { it.messageId }.filter { it in wanted }
            if (here.isEmpty()) continue
            out.getOrPut(id) { mutableListOf() } += here.map { MessageId(it) }
            wanted -= here.toSet()
        }
        return out
    }

    // ---- conversations, which only the server may name ---------------------------------------------

    override suspend fun openCircleConversation(circleId: CircleId): ConversationHandle =
        open("/v1/circles/${circleId.value}/conversation")

    override suspend fun openDirectConversation(other: AccountId): ConversationHandle =
        open("/v1/conversations/direct/${other.value}")

    /**
     * Both endpoints are create-or-find and answer with the same body, so one helper serves both.
     *
     * A refusal is mapped to the domain's own error rather than to a generic failure, because the
     * caller has to tell "you are not in this circle" from "the network is down": the first is final
     * and the second must leave the conversation unopened for a later attempt.
     */
    private suspend fun open(path: String): ConversationHandle {
        val outcome = session.withAccess { access ->
            val response = try {
                client.post(url(path)) { bearer(access); contentType(ContentType.Application.Json) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) {
                return@withAccess ApiResult.Ok(
                    ConversationHandle.Refused(
                        when (response.status) {
                            HttpStatusCode.NotFound -> MessagingError.ConversationNotFound
                            HttpStatusCode.Forbidden -> MessagingError.Denied(DenialReason.NotAMember)
                            HttpStatusCode.Gone -> MessagingError.ConversationClosed
                            else -> MessagingError.StorageUnavailable
                        }
                    )
                )
            }
            val dto = json.decodeFromString(ConversationResponseBody.serializer(), response.bodyAsText()).conversation
            ApiResult.Ok(
                ConversationHandle.Open(
                    serverId = ConversationId(dto.conversationId),
                    createdAt = dto.createdAt,
                    lastSequence = dto.lastSequence
                )
            )
        }
        return when (outcome) {
            is AccountOutcome.Ok -> outcome.value
            AccountOutcome.Offline -> ConversationHandle.Offline
            AccountOutcome.SignedOut -> ConversationHandle.Refused(MessagingError.NotSignedIn)
            is AccountOutcome.Failed -> ConversationHandle.Refused(MessagingError.StorageUnavailable)
        }
    }

    // ---- plumbing ----------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    /** A call whose only answer is whether the server took it. */
    private suspend fun acknowledgeOnly(request: suspend (Secret) -> HttpResponse): SyncAck {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            ApiResult.Ok(if (response.status.isSuccess()) SyncAck.Accepted(null, null, nowFrom(response)) else response.toAck())
        }
        return outcome.orUnavailable()
    }

    private suspend fun <B : Any, R> ack(
        responseSerializer: KSerializer<R>,
        path: String,
        bodySerializer: KSerializer<B>,
        body: B,
        map: (R) -> SyncAck
    ): SyncAck {
        val outcome = session.withAccess { access ->
            val response = try {
                client.post(url(path)) {
                    bearer(access); contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(bodySerializer, body))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(response.toAck())
            val decoded = try {
                map(json.decodeFromString(responseSerializer, response.bodyAsText()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The server accepted it and we could not read the answer. Reporting failure would
                // invite a retry of something already applied; the operation id makes that safe, so
                // "accepted with nothing known" is the truthful answer.
                SyncAck.Accepted(null, null, nowFrom(response))
            }
            ApiResult.Ok(decoded)
        }
        return outcome.orUnavailable()
    }

    private suspend fun <B, T> call(
        serializer: KSerializer<B>,
        request: suspend (Secret) -> HttpResponse,
        map: (B) -> T
    ): T? {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(null)
            val mapped = try {
                map(json.decodeFromString(serializer, response.bodyAsText()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value
    }

    private fun nowFrom(response: HttpResponse): java.time.Instant = java.time.Instant.now()

    /** The server's refusal, in the vocabulary the delivery state understands. */
    private fun HttpResponse.toAck(): SyncAck = when (status) {
        HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> SyncAck.Unauthorized
        HttpStatusCode.NotFound -> SyncAck.Rejected(FailureReason.ConversationUnavailable)
        HttpStatusCode.Conflict -> SyncAck.Rejected(FailureReason.Rejected)
        HttpStatusCode.TooManyRequests -> SyncAck.Rejected(FailureReason.RateLimited)
        HttpStatusCode.BadRequest -> SyncAck.Rejected(FailureReason.Rejected)
        else -> SyncAck.Unavailable
    }

    private fun AccountOutcome<SyncAck>.orUnavailable(): SyncAck = when (this) {
        is AccountOutcome.Ok -> value
        // No session is a verdict about this device, not a network problem: the delivery state
        // must say Unauthorized so the surface stops retrying and says why.
        is AccountOutcome.SignedOut -> SyncAck.Unauthorized
        else -> SyncAck.Unavailable
    }
}
