package com.cirava.backend.messaging

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.messaging.Conversation
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.domain.messaging.ConversationKind
import com.cirava.app.domain.messaging.ConversationLifecycle
import com.cirava.app.domain.messaging.ConversationMembership
import com.cirava.app.domain.messaging.DirectPairKey
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationGolden
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.testing.TestInfra
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * The messaging half of authorization parity (docs/adr/0045).
 *
 * Until Phase 16 every conversation case in the golden table was **skipped** by
 * `CircleAuthorityParityTest`, honestly — there was no server-side conversation to replay against,
 * and its skip test named them. So no messaging rule had ever been proven against a real row: the
 * app's answer was the only answer anybody had checked.
 *
 * This is the replay. Each case's context is rebuilt from rows through
 * `CircleAuthority.conversationContext` and the evaluator is asked again; a disagreement is a
 * failure, not a note.
 *
 * It is a separate class from the circle parity test for a reason rather than for tidiness: a
 * **direct** conversation has no circle at all, so the circle harness cannot express one — it begins
 * by loading a circle and would skip every direct case by shape. Those are the majority of messaging
 * cases and the ones where a mistake is least visible, so they need a harness that can hold them.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConversationAuthorityParityTest {
    private val db: Db = TestInfra.openDb()

    @BeforeEach
    fun clean() { runBlocking { TestInfra.clear(db) } }

    @AfterAll
    fun close() = db.close()

    /** The messaging actions that must every one of them reach the server-side check. */
    private val messagingActions = setOf(
        Action.ViewConversation, Action.SendMessage, Action.LeaveConversation,
        Action.EditOwnMessage, Action.DeleteOwnMessage, Action.ReactToMessage
    )

    /**
     * A case this harness can reproduce: one that is about a conversation or a message, and whose
     * context describes the conversation the resource names.
     *
     * A case that hands the evaluator a conversation belonging to somebody else's resource is
     * testing input hygiene rather than a rule, and a row lookup cannot reproduce it — the lookup
     * would simply find the right row and the case would pass for the wrong reason.
     */
    private fun applicable(c: AuthorizationGolden.Case): Boolean {
        val conversation = c.context.conversation ?: return false
        val resourceConversation = when (val r = c.resource) {
            is Resource.ConversationResource -> r.conversationId
            is Resource.MessageResource -> r.conversationId
            // A circle action aimed at a conversation resource is a mismatch case and belongs here
            // too: the context still describes a real conversation.
            else -> conversation.id
        }
        if (conversation.id != resourceConversation) return false
        c.context.conversationMembership?.let { if (it.accountId != c.subject || it.conversationId != conversation.id) return false }
        return true
    }

    private class Ids {
        private val accounts = mutableMapOf<AccountId, UUID>()
        private val circles = mutableMapOf<CircleId, UUID>()
        private val conversations = mutableMapOf<ConversationId, UUID>()
        fun account(id: AccountId) = accounts.getOrPut(id) { UUID.randomUUID() }
        fun circle(id: CircleId) = circles.getOrPut(id) { UUID.randomUUID() }
        fun conversation(id: ConversationId) = conversations.getOrPut(id) { UUID.randomUUID() }
    }

    private fun Tx.account(id: UUID) {
        execute(
            "INSERT INTO accounts (id, email, email_verified_at, state, created_at, updated_at) VALUES (?, ?, now(), 'active', now(), now())",
            id, "$id@example.com"
        )
    }

    /**
     * A membership row in whatever state the case recorded, written directly.
     *
     * The store deliberately offers only "join" and "end", because those are the only transitions
     * production has any business making. A parity harness has to be able to state an arbitrary
     * interval, so it writes one rather than the store growing a setter nothing else would use.
     */
    private fun Tx.member(conversation: UUID, account: UUID, m: ConversationMembership) {
        execute(
            """
            INSERT INTO conversation_members (conversation_id, account_id, state, joined_at, left_at)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            conversation, account, m.state.name, m.joinedAt, m.leftAt
        )
    }

    @Test
    fun `every conversation golden case decides identically when the context is built from rows`() = runBlocking {
        val cases = AuthorizationGolden.cases.filter(::applicable)
        assertTrue(cases.size >= 15, "expected the messaging rules of the table to apply, got ${cases.size}")
        assertEquals(
            messagingActions,
            cases.map { it.action }.filter { it in messagingActions }.toSet(),
            "every messaging action reaches the server-side check"
        )

        val failures = mutableListOf<String>()
        for (c in cases) {
            val ids = Ids()
            val conversation = c.context.conversation!!
            val conversationUuid = ids.conversation(conversation.id)
            val decision = db.transaction { tx ->
                val everyone = listOfNotNull(
                    c.subject,
                    conversation.createdBy,
                    c.context.subjectMembership?.accountId,
                    c.context.conversationMembership?.accountId,
                    (c.resource as? Resource.MessageResource)?.sender
                ).distinct()
                everyone.forEach { tx.account(ids.account(it)) }

                // The circle, only when the conversation has one. A direct conversation is stored
                // with no circle at all, which is the case this harness exists to be able to express.
                val circle = c.context.circle
                val circleUuid = circle?.let { ids.circle(it.id) }
                if (circle != null && circleUuid != null) {
                    CircleStore.insertCircle(
                        tx,
                        circle.copy(id = CircleId(circleUuid.toString()), createdBy = AccountId(ids.account(circle.createdBy).toString()))
                    )
                    c.context.subjectMembership?.let { m ->
                        CircleStore.upsertMembership(
                            tx,
                            m.copy(circleId = CircleId(circleUuid.toString()), accountId = AccountId(ids.account(m.accountId).toString()))
                        )
                    }
                }

                val stored = Conversation(
                    id = ConversationId(conversationUuid.toString()),
                    kind = conversation.kind,
                    circleId = circleUuid?.takeIf { conversation.kind == ConversationKind.Circle }?.let { CircleId(it.toString()) },
                    createdBy = AccountId(ids.account(conversation.createdBy).toString()),
                    createdAt = conversation.createdAt,
                    lifecycle = conversation.lifecycle
                )
                val pairKey = if (stored.kind == ConversationKind.Direct) {
                    DirectPairKey.of(AccountId(UUID.randomUUID().toString()), AccountId(UUID.randomUUID().toString())).value
                } else {
                    null
                }
                ConversationStore.insert(tx, stored, pairKey)

                c.context.conversationMembership?.let { m ->
                    tx.member(conversationUuid, ids.account(m.accountId), m)
                }

                // The message the case is about: a real row with the sender the resource names, so
                // the rule's ownership check compares real ids rather than a fixture's intent.
                val resource = when (val r = c.resource) {
                    is Resource.MessageResource -> {
                        val sequence = ConversationStore.allocateSequence(tx, conversationUuid)
                        val clientId = UUID.randomUUID()
                        ConversationStore.insertMessage(
                            tx,
                            MessageRow(
                                id = UUID.randomUUID(), conversationId = conversationUuid,
                                senderId = ids.account(r.sender), clientMessageId = clientId,
                                operationId = UUID.randomUUID(), sequence = sequence,
                                body = "hello", createdAt = Instant.parse("2026-01-01T00:00:00Z")
                            )
                        )
                        Resource.MessageResource(
                            stored.id, stored.circleId,
                            com.cirava.app.domain.messaging.MessageId(clientId.toString()),
                            AccountId(ids.account(r.sender).toString())
                        )
                    }
                    is Resource.ConversationResource -> Resource.ConversationResource(stored.id, stored.circleId)
                    is Resource.CircleResource -> Resource.CircleResource(CircleId(circleUuid!!.toString()))
                    else -> r
                }

                val context = CircleAuthority.conversationContext(tx, conversationUuid, ids.account(c.subject), c.context.now)
                    ?: error("the conversation this case describes was not stored")
                PermissionEvaluator.evaluate(AccountId(ids.account(c.subject).toString()), c.action, resource, context)
            }
            if (decision != c.expected) failures += "${c.name}: expected ${c.expected} but rows gave $decision"
        }
        assertTrue(failures.isEmpty(), "server-side messaging parity failures:\n" + failures.joinToString("\n"))
    }

    /**
     * The cases this harness does not replay, and the only reasons it may not.
     *
     * Without this a case could quietly stop being tested by acquiring a shape the filter drops,
     * which is exactly how the planner's `ViewGatheringArrival` cases went missing for a while.
     */
    @Test
    fun `the skipped messaging cases are exactly the ones no row can express`() {
        val messaging = AuthorizationGolden.cases.filter { c ->
            c.action in messagingActions || c.resource is Resource.ConversationResource || c.resource is Resource.MessageResource
        }
        val skipped = messaging.filterNot(::applicable)
        for (c in skipped) {
            val ctx = c.context
            val noConversation = ctx.conversation == null
            val mismatchedConversation = ctx.conversation?.let { conv ->
                when (val r = c.resource) {
                    is Resource.ConversationResource -> conv.id != r.conversationId
                    is Resource.MessageResource -> conv.id != r.conversationId
                    else -> false
                }
            } == true
            val foreignMembership = ctx.conversationMembership?.let {
                it.accountId != c.subject || it.conversationId != ctx.conversation?.id
            } == true
            assertTrue(
                noConversation || mismatchedConversation || foreignMembership,
                "unexpectedly skipped: ${c.name}"
            )
        }
    }
}
