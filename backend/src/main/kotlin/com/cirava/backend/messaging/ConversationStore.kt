package com.cirava.backend.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.ConversationMembershipState
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import com.cirava.contract.v1.MessagingChangeKinds
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * One message as the server holds it (V011). Wider than the app's `Message` in the facts the server
 * owns — the sequence it assigned, the client ids it kept — and narrower in the facts that belong to
 * a device, like a local order or a delivery state.
 *
 * [toString] never carries the body. A message's words do not belong in a log line, a metric label
 * or a crash report, and the only way to guarantee that is for the type to refuse to print them.
 */
data class MessageRow(
    val id: UUID,
    val conversationId: UUID,
    val senderId: UUID,
    val clientMessageId: UUID,
    val operationId: UUID,
    val sequence: Long,
    val body: String,
    val createdAt: Instant,
    val clientCreatedAt: Instant? = null,
    val revision: Int = 0,
    val editedAt: Instant? = null,
    val deletedAt: Instant? = null,
    val deletedBy: UUID? = null
) {
    val isDeleted: Boolean get() = deletedAt != null

    override fun toString(): String =
        "MessageRow(id=$id, conversation=$conversationId, seq=$sequence, revision=$revision, deleted=$isDeleted, body=[${body.length} chars])"
}

/** One person's reaction. The emoji is a fixed vocabulary item, not free text, so it may be printed. */
data class ReactionRow(val messageId: UUID, val accountId: UUID, val emoji: String, val createdAt: Instant)

/** A device's acknowledgement that a message arrived. The only source of "Delivered". */
data class DeliveryRow(val messageId: UUID, val accountId: UUID, val acknowledgedAt: Instant)

/**
 * One row of the change log: what changed and where, never what it now says.
 *
 * A catching-up device reads these to learn *which* objects moved, then reads the objects
 * themselves under the same authorization as any other read. That is why the log can be small and
 * why it never becomes a second copy of the conversation.
 */
data class ChangeRow(
    val conversationId: UUID,
    val sequence: Long,
    /** [MessagingChangeKinds]. */
    val kind: String,
    val messageId: UUID? = null,
    val accountId: UUID? = null,
    val at: Instant
)

/**
 * A member row, plus the read position and receipt choice the domain type has no place for.
 *
 * The position is held twice on purpose. [lastReadMessageId] is the **server's** id, which is what
 * the column stores and what a sequence lookup needs; [lastReadClientMessageId] is the id the
 * sending device generated, which is the only name for a message that ever goes on the wire. Keeping
 * both is how the server stays internally consistent without leaking an id the phones never learned
 * (docs/adr/0045).
 */
data class MemberRow(
    val membership: ConversationMembership,
    val lastReadMessageId: UUID? = null,
    val lastReadClientMessageId: UUID? = null,
    val lastReadAt: Instant? = null,
    val shareReadReceipts: Boolean = false
)

object ConversationStore {

    /**
     * Every member read, with the read position's **client** id joined in.
     *
     * One query rather than a lookup per member: the wire only ever names a message by the id the
     * sending device generated, and the column stores the server's, so the translation has to happen
     * somewhere. Here it costs a left join on a primary key.
     */
    private const val MEMBER_SELECT =
        "SELECT m.*, msg.client_message_id AS last_read_client_id FROM conversation_members m " +
            "LEFT JOIN messages msg ON msg.id = m.last_read_message_id"

    // ---- conversations --------------------------------------------------------------------------

    /**
     * One conversation. [forUpdate] takes the row lock, which is also the sequence allocator's lock:
     * every write that needs an order takes it, so two simultaneous sends cannot be given the same
     * position.
     */
    fun get(tx: Tx, id: UUID, forUpdate: Boolean = false): Conversation? =
        tx.queryOne("SELECT * FROM conversations WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toConversation() }

    fun lastSequence(tx: Tx, id: UUID): Long? =
        tx.queryOne("SELECT last_sequence FROM conversations WHERE id = ?", id) { it.getLong("last_sequence") }

    /** The direct conversation between a pair, whatever order the caller named them in. */
    fun findDirect(tx: Tx, pairKey: String): Conversation? =
        tx.queryOne("SELECT * FROM conversations WHERE direct_pair_key = ?", pairKey) { it.toConversation() }

    fun findForCircle(tx: Tx, circleId: UUID): Conversation? =
        tx.queryOne("SELECT * FROM conversations WHERE circle_id = ?", circleId) { it.toConversation() }

    fun insert(tx: Tx, c: Conversation, directPairKey: String?) {
        tx.execute(
            """
            INSERT INTO conversations (id, kind, circle_id, direct_pair_key, created_by, created_at, lifecycle, closed_at, last_sequence)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0)
            """.trimIndent(),
            UUID.fromString(c.id.value), c.kind.name, c.circleId?.let { UUID.fromString(it.value) }, directPairKey,
            UUID.fromString(c.createdBy.value), c.createdAt, lifecycleName(c.lifecycle), closedAt(c.lifecycle)
        )
    }

    fun close(tx: Tx, id: UUID, at: Instant): Int =
        tx.execute("UPDATE conversations SET lifecycle = 'Closed', closed_at = ? WHERE id = ? AND lifecycle = 'Active'", at, id)

    /** The conversations this account has a row in, whatever its state: a former member still sees why. */
    fun conversationsOf(tx: Tx, accountId: UUID, limit: Int): List<Conversation> =
        tx.query(
            """
            SELECT c.* FROM conversations c
            JOIN conversation_members m ON m.conversation_id = c.id
            WHERE m.account_id = ?
            ORDER BY c.last_sequence DESC, c.created_at DESC
            LIMIT ?
            """.trimIndent(),
            accountId, limit
        ) { it.toConversation() }

    /**
     * Takes the next sequence in this conversation. **The caller must already hold the row** via
     * [get] with `forUpdate`, which is what makes the result unique: the increment and the read are
     * one statement, and the lock serialises two senders who arrived together.
     */
    fun allocateSequence(tx: Tx, id: UUID): Long =
        tx.queryOne("UPDATE conversations SET last_sequence = last_sequence + 1 WHERE id = ? RETURNING last_sequence", id) {
            it.getLong("last_sequence")
        } ?: throw IllegalStateException("conversation disappeared while allocating a sequence")

    // ---- membership -----------------------------------------------------------------------------

    fun member(tx: Tx, conversationId: UUID, accountId: UUID): MemberRow? =
        tx.queryOne(MEMBER_SELECT + " WHERE m.conversation_id = ? AND m.account_id = ?", conversationId, accountId) { it.toMember() }

    fun members(tx: Tx, conversationId: UUID): List<MemberRow> =
        tx.query(MEMBER_SELECT + " WHERE m.conversation_id = ? ORDER BY m.joined_at, m.account_id", conversationId) { it.toMember() }

    fun membersOf(tx: Tx, conversationIds: Collection<UUID>): Map<UUID, List<MemberRow>> {
        if (conversationIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", conversationIds.toTypedArray())
        return tx.query(MEMBER_SELECT + " WHERE m.conversation_id = ANY(?)", array) {
            it.getObject("conversation_id", UUID::class.java) to it.toMember()
        }.groupBy({ it.first }, { it.second })
    }

    /** The accounts that may currently receive anything about this conversation. */
    fun activeMemberIds(tx: Tx, conversationId: UUID): Set<UUID> =
        tx.query("SELECT account_id FROM conversation_members WHERE conversation_id = ? AND state = 'Active'", conversationId) {
            it.getObject("account_id", UUID::class.java)
        }.toSet()

    /**
     * Starts or restarts a membership interval. A **new** interval on a rejoin: `joined_at` moves
     * forward to now, which is the join-forward rule, and is why this is an upsert that overwrites
     * the boundary rather than one that preserves it.
     */
    fun joinMember(tx: Tx, conversationId: UUID, accountId: UUID, at: Instant) {
        tx.execute(
            """
            INSERT INTO conversation_members (conversation_id, account_id, state, joined_at, left_at)
            VALUES (?, ?, 'Active', ?, NULL)
            ON CONFLICT (conversation_id, account_id) DO UPDATE SET
                state = 'Active', joined_at = excluded.joined_at, left_at = NULL
            WHERE conversation_members.state <> 'Active'
            """.trimIndent(),
            conversationId, accountId, at
        )
    }

    /**
     * Starts an interval at [from], whatever the row said before.
     *
     * Distinct from [joinMember], which refuses to touch an already-active membership. This one is for
     * the case where the row *is* active but its boundary is wrong — somebody who left a circle and
     * rejoined, whose removal nobody had noticed yet. Moving the boundary forward is the join-forward
     * rule; it never moves backwards, which is what the `GREATEST` guards.
     */
    fun restartMember(tx: Tx, conversationId: UUID, accountId: UUID, from: Instant) {
        tx.execute(
            """
            INSERT INTO conversation_members (conversation_id, account_id, state, joined_at, left_at)
            VALUES (?, ?, 'Active', ?, NULL)
            ON CONFLICT (conversation_id, account_id) DO UPDATE SET
                state = 'Active',
                joined_at = GREATEST(conversation_members.joined_at, excluded.joined_at),
                left_at = NULL
            """.trimIndent(),
            conversationId, accountId, from
        )
    }

    /** Ends an interval. Idempotent: ending one that has already ended changes nothing. */
    fun endMembership(tx: Tx, conversationId: UUID, accountId: UUID, state: ConversationMembershipState, at: Instant): Int {
        require(state.isTerminal) { "endMembership needs a terminal state" }
        return tx.execute(
            "UPDATE conversation_members SET state = ?, left_at = ? WHERE conversation_id = ? AND account_id = ? AND state = 'Active'",
            state.name, at, conversationId, accountId
        )
    }

    fun setReadPosition(tx: Tx, conversationId: UUID, accountId: UUID, messageId: UUID, at: Instant, share: Boolean): Int =
        tx.execute(
            """
            UPDATE conversation_members
            SET last_read_message_id = ?, last_read_at = ?, share_read_receipts = ?
            WHERE conversation_id = ? AND account_id = ?
            """.trimIndent(),
            messageId, at, share, conversationId, accountId
        )

    // ---- messages -------------------------------------------------------------------------------

    fun getMessage(tx: Tx, id: UUID, forUpdate: Boolean = false): MessageRow? =
        tx.queryOne("SELECT * FROM messages WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toMessage() }

    /** The idempotency read: has this device's message already landed here? */
    fun findByClientId(tx: Tx, conversationId: UUID, clientMessageId: UUID): MessageRow? =
        tx.queryOne("SELECT * FROM messages WHERE conversation_id = ? AND client_message_id = ?", conversationId, clientMessageId) { it.toMessage() }

    fun insertMessage(tx: Tx, m: MessageRow) {
        tx.execute(
            """
            INSERT INTO messages (id, conversation_id, sender_id, client_message_id, operation_id, server_sequence,
                                  body, created_at, client_created_at, revision, edited_at, deleted_at, deleted_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            m.id, m.conversationId, m.senderId, m.clientMessageId, m.operationId, m.sequence,
            m.body, m.createdAt, m.clientCreatedAt, m.revision, m.editedAt, m.deletedAt, m.deletedBy
        )
    }

    /**
     * Applies an edit, but only on top of the revision the editor was looking at. Returns false when
     * the row has moved on — a refusal the caller reports as a conflict rather than overwriting
     * somebody else's newer words.
     */
    fun applyEdit(tx: Tx, id: UUID, expectedRevision: Int, body: String, at: Instant): Boolean =
        tx.execute(
            """
            UPDATE messages SET body = ?, revision = revision + 1, edited_at = ?
            WHERE id = ? AND revision = ? AND deleted_at IS NULL
            """.trimIndent(),
            body, at, id, expectedRevision
        ) == 1

    /** A tombstone: the words go, the place in the order stays. Idempotent. */
    fun applyDeletion(tx: Tx, id: UUID, by: UUID, at: Instant): Boolean =
        tx.execute("UPDATE messages SET body = '', deleted_at = ?, deleted_by = ? WHERE id = ? AND deleted_at IS NULL", at, by, id) == 1

    /**
     * One bounded page of history, newest first, optionally above a cursor.
     *
     * [notBefore] is the reader's join-forward boundary and is applied **in the query**: history
     * they were not present for is not fetched and then filtered, it is never read.
     */
    fun history(tx: Tx, conversationId: UUID, notBefore: Instant, before: Long?, limit: Int): List<MessageRow> =
        if (before == null) {
            tx.query(
                """
                SELECT * FROM messages WHERE conversation_id = ? AND created_at >= ?
                ORDER BY server_sequence DESC LIMIT ?
                """.trimIndent(),
                conversationId, notBefore, limit
            ) { it.toMessage() }
        } else {
            tx.query(
                """
                SELECT * FROM messages WHERE conversation_id = ? AND created_at >= ? AND server_sequence < ?
                ORDER BY server_sequence DESC LIMIT ?
                """.trimIndent(),
                conversationId, notBefore, before, limit
            ) { it.toMessage() }
        }

    fun messagesByIds(tx: Tx, ids: Collection<UUID>): Map<UUID, MessageRow> {
        if (ids.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", ids.toTypedArray())
        return tx.query("SELECT * FROM messages WHERE id = ANY(?)", array) { it.toMessage() }.associateBy { it.id }
    }

    // ---- reactions and acknowledgements ----------------------------------------------------------

    fun reactionsFor(tx: Tx, messageIds: Collection<UUID>): Map<UUID, List<ReactionRow>> {
        if (messageIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", messageIds.toTypedArray())
        return tx.query("SELECT * FROM message_reactions WHERE message_id = ANY(?) ORDER BY created_at", array) { it.toReaction() }
            .groupBy { it.messageId }
    }

    /** One per person: a second reaction replaces the first rather than adding to it. */
    fun setReaction(tx: Tx, messageId: UUID, accountId: UUID, emoji: String, at: Instant) {
        tx.execute(
            """
            INSERT INTO message_reactions (message_id, account_id, emoji, created_at) VALUES (?, ?, ?, ?)
            ON CONFLICT (message_id, account_id) DO UPDATE SET emoji = excluded.emoji, created_at = excluded.created_at
            """.trimIndent(),
            messageId, accountId, emoji, at
        )
    }

    fun clearReaction(tx: Tx, messageId: UUID, accountId: UUID): Int =
        tx.execute("DELETE FROM message_reactions WHERE message_id = ? AND account_id = ?", messageId, accountId)

    /** Records that a device received a message. Idempotent: the first acknowledgement is the one kept. */
    fun acknowledge(tx: Tx, messageId: UUID, accountId: UUID, at: Instant): Boolean =
        tx.execute(
            "INSERT INTO message_deliveries (message_id, account_id, acknowledged_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            messageId, accountId, at
        ) == 1

    /** Which of these messages anybody other than their sender has acknowledged. */
    fun acknowledgedMessageIds(tx: Tx, messageIds: Collection<UUID>): Set<UUID> {
        if (messageIds.isEmpty()) return emptySet()
        val array = tx.connection.createArrayOf("uuid", messageIds.toTypedArray())
        return tx.query(
            """
            SELECT DISTINCT d.message_id FROM message_deliveries d
            JOIN messages m ON m.id = d.message_id
            WHERE d.message_id = ANY(?) AND d.account_id <> m.sender_id
            """.trimIndent(),
            array
        ) { it.getObject("message_id", UUID::class.java) }.toSet()
    }

    fun deliveriesFor(tx: Tx, messageIds: Collection<UUID>): List<DeliveryRow> {
        if (messageIds.isEmpty()) return emptyList()
        val array = tx.connection.createArrayOf("uuid", messageIds.toTypedArray())
        return tx.query("SELECT * FROM message_deliveries WHERE message_id = ANY(?)", array) { it.toDelivery() }
    }

    // ---- the change log -------------------------------------------------------------------------

    /**
     * Appends one change at an already-allocated sequence. Called inside the same transaction as the
     * write it describes, so a change that is visible was durable first.
     */
    fun appendChange(tx: Tx, change: ChangeRow) {
        tx.execute(
            "INSERT INTO conversation_changes (conversation_id, sequence, kind, message_id, account_id, at) VALUES (?, ?, ?, ?, ?, ?)",
            change.conversationId, change.sequence, change.kind, change.messageId, change.accountId, change.at
        )
    }

    /**
     * Everything that happened after [after], oldest first, bounded. The primary key serves this
     * exactly, which is the point of having one log rather than six queries to reconcile.
     */
    fun changesAfter(tx: Tx, conversationId: UUID, after: Long, limit: Int): List<ChangeRow> =
        tx.query(
            """
            SELECT * FROM conversation_changes
            WHERE conversation_id = ? AND sequence > ?
            ORDER BY sequence LIMIT ?
            """.trimIndent(),
            conversationId, after, limit
        ) { it.toChange() }

    // ---- retention ------------------------------------------------------------------------------

    /**
     * Drops change-log rows older than [before].
     *
     * The log exists so a device can catch up; once every device has, a row is dead weight. A phone
     * offline longer than the window is not stranded — it reads history instead, which is slower and
     * complete — so this can be pruned without anybody losing a message. That is the whole reason the
     * log holds references rather than content: pruning it throws away bookkeeping, not conversation.
     */
    fun pruneChanges(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM conversation_changes WHERE at < ?", before)

    /**
     * Closes conversations nobody is in any more, and returns how many.
     *
     * A direct conversation both people left, and a circle conversation whose circle dissolved, are
     * not conversations; they are rows waiting for this. Closing rather than deleting, because a
     * closed conversation is still readable by whoever was in it — leaving is not a request to have
     * what was said taken away from the other person.
     */
    fun closeAbandoned(tx: Tx, at: Instant): Int =
        tx.execute(
            """
            UPDATE conversations SET lifecycle = 'Closed', closed_at = ?
            WHERE lifecycle = 'Active'
              AND NOT EXISTS (
                SELECT 1 FROM conversation_members m WHERE m.conversation_id = conversations.id AND m.state = 'Active'
              )
            """.trimIndent(),
            at
        )

    /**
     * Deletes conversations that have been closed since before [before], with everything they hold.
     *
     * This is the one place a message is dropped for age, and it is reached only after the
     * conversation itself has been dead for the whole window: nobody's live chat is pruned by time.
     * Cascades to members, messages, reactions, deliveries and the change log.
     */
    fun deleteClosedBefore(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM conversations WHERE closed_at IS NOT NULL AND closed_at < ?", before)

    // ---- mappers --------------------------------------------------------------------------------

    private fun lifecycleName(l: ConversationLifecycle) = when (l) {
        ConversationLifecycle.Active -> "Active"
        is ConversationLifecycle.Closed -> "Closed"
    }

    private fun closedAt(l: ConversationLifecycle) = (l as? ConversationLifecycle.Closed)?.at

    private fun ResultSet.toConversation(): Conversation {
        val closed = instantOrNull("closed_at")
        return Conversation(
            id = ConversationId(getObject("id", UUID::class.java).toString()),
            kind = ConversationKind.valueOf(getString("kind")),
            circleId = getObject("circle_id", UUID::class.java)?.let { CircleId(it.toString()) },
            createdBy = AccountId(getObject("created_by", UUID::class.java).toString()),
            createdAt = instant("created_at"),
            lifecycle = if (closed == null) ConversationLifecycle.Active else ConversationLifecycle.Closed(closed)
        )
    }

    private fun ResultSet.toMember(): MemberRow = MemberRow(
        membership = ConversationMembership(
            conversationId = ConversationId(getObject("conversation_id", UUID::class.java).toString()),
            accountId = AccountId(getObject("account_id", UUID::class.java).toString()),
            state = ConversationMembershipState.valueOf(getString("state")),
            joinedAt = instant("joined_at"),
            leftAt = instantOrNull("left_at")
        ),
        lastReadMessageId = getObject("last_read_message_id", UUID::class.java),
        lastReadClientMessageId = getObject("last_read_client_id", UUID::class.java),
        lastReadAt = instantOrNull("last_read_at"),
        shareReadReceipts = getBoolean("share_read_receipts")
    )

    private fun ResultSet.toMessage() = MessageRow(
        id = getObject("id", UUID::class.java),
        conversationId = getObject("conversation_id", UUID::class.java),
        senderId = getObject("sender_id", UUID::class.java),
        clientMessageId = getObject("client_message_id", UUID::class.java),
        operationId = getObject("operation_id", UUID::class.java),
        sequence = getLong("server_sequence"),
        body = getString("body"),
        createdAt = instant("created_at"),
        clientCreatedAt = instantOrNull("client_created_at"),
        revision = getInt("revision"),
        editedAt = instantOrNull("edited_at"),
        deletedAt = instantOrNull("deleted_at"),
        deletedBy = getObject("deleted_by", UUID::class.java)
    )

    private fun ResultSet.toReaction() = ReactionRow(
        messageId = getObject("message_id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        emoji = getString("emoji"),
        createdAt = instant("created_at")
    )

    private fun ResultSet.toDelivery() = DeliveryRow(
        messageId = getObject("message_id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        acknowledgedAt = instant("acknowledged_at")
    )

    private fun ResultSet.toChange() = ChangeRow(
        conversationId = getObject("conversation_id", UUID::class.java),
        sequence = getLong("sequence"),
        kind = getString("kind"),
        messageId = getObject("message_id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        at = instant("at")
    )
}
