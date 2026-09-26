package com.cirava.app.domain.messaging

import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/** Client-generated (UUID) and stable for the message's whole life; a backend may add its own id beside it, never instead. */
@JvmInline
value class MessageId(val value: String) {
    init {
        require(value.isNotBlank()) { "MessageId must not be blank" }
    }
}

/**
 * The identity of one *attempt to change the shared conversation* — send, edit,
 * delete, react. A retry reuses the same id, so a backend that receives it twice
 * applies it once. Never the body, never a timestamp (docs/adr/0030).
 */
@JvmInline
value class OperationId(val value: String) {
    init {
        require(value.isNotBlank()) { "OperationId must not be blank" }
    }
}

/** Why an operation did not reach the backend. Shown as calm copy, never as a raw error. */
enum class FailureReason {
    /** No backend is connected on this build; the operation waits on this phone. Retryable when one exists. */
    NoRemote,
    Unauthorized,
    Rejected,
    RateLimited,
    ConversationUnavailable,
    Unavailable
}

/**
 * What is known about an operation's synchronisation, kept apart from what the
 * message *is*. A deleted message may be Delivered; an undelivered one still exists.
 * Without a backend nothing ever passes [AwaitingRemote] (docs/adr/0030).
 */
sealed interface DeliveryState {
    /** Written locally; not yet offered to a gateway. */
    data object LocalPending : DeliveryState

    /** Offered, or waiting to be offered, to a backend that has not acknowledged it. The honest state on this build. */
    data object AwaitingRemote : DeliveryState

    /** The backend accepted it. Only ever set from a real acknowledgement. */
    data class Sent(val at: Instant) : DeliveryState

    /** The backend reports the other side received it. Only ever set from a real acknowledgement. */
    data class Delivered(val at: Instant) : DeliveryState

    data class Failed(val reason: FailureReason, val at: Instant) : DeliveryState {
        val retryable: Boolean get() = reason == FailureReason.NoRemote || reason == FailureReason.RateLimited || reason == FailureReason.Unavailable
    }

    val isSettled: Boolean get() = this is Sent || this is Delivered
}

/**
 * What a delivery state may become (docs/adr/0045).
 *
 * Written for Phase 16, because once a server, a realtime frame, a push wake-up and a replayed
 * queue can all touch the same message, "how did this say *Sent*?" stops being answerable by
 * reading one function. The table makes the answer structural:
 *
 *  - **Nothing reaches [DeliveryState.Sent] except from a state that has not been sent yet.**
 *    A late or duplicated acknowledgement cannot re-send an already-sent message, and no
 *    failure of a later operation can un-send one.
 *  - **[DeliveryState.Delivered] is reachable only from [DeliveryState.Sent].** A recipient
 *    cannot have received what the server never accepted, so an out-of-order
 *    `DeliveredToOthers` for an unsent message is refused rather than believed.
 *  - **Neither settled state goes backwards.** Not to `Failed`, not to `AwaitingRemote`, not to
 *    `LocalPending`. A message the family has seen does not become unsent.
 *  - A retry leaves `Failed` through `LocalPending`, which is the only way back into the send
 *    path and keeps "this is being tried again" distinguishable from "this failed".
 *
 * Re-applying the same kind of state is allowed, because a retried acknowledgement and a
 * replayed queue entry are both ordinary and must be no-ops rather than errors.
 */
object DeliveryTransitions {

    /** The five states as bare kinds, so a table can be written over them. */
    enum class Kind { LocalPending, AwaitingRemote, Sent, Delivered, Failed }

    fun kindOf(state: DeliveryState): Kind = when (state) {
        DeliveryState.LocalPending -> Kind.LocalPending
        DeliveryState.AwaitingRemote -> Kind.AwaitingRemote
        is DeliveryState.Sent -> Kind.Sent
        is DeliveryState.Delivered -> Kind.Delivered
        is DeliveryState.Failed -> Kind.Failed
    }

    private val allowed: Map<Kind, Set<Kind>> = mapOf(
        Kind.LocalPending to setOf(Kind.AwaitingRemote, Kind.Sent, Kind.Failed),
        Kind.AwaitingRemote to setOf(Kind.Sent, Kind.Failed),
        // A retry goes back through LocalPending; it never jumps straight to Sent without a send.
        Kind.Failed to setOf(Kind.LocalPending, Kind.AwaitingRemote),
        Kind.Sent to setOf(Kind.Delivered),
        Kind.Delivered to emptySet()
    )

    fun canTransition(from: DeliveryState, to: DeliveryState): Boolean {
        val a = kindOf(from)
        val b = kindOf(to)
        return a == b || b in allowed.getValue(a)
    }

    /** [to] when the move is allowed, otherwise [from] unchanged. What a reconciler should use. */
    fun advance(from: DeliveryState, to: DeliveryState): DeliveryState = if (canTransition(from, to)) to else from
}

/** One person's reaction to a message. Others' reactions only ever arrive from the backend. */
data class Reaction(
    val accountId: AccountId,
    val emoji: String,
    val createdAt: Instant
) {
    init {
        require(emoji in ReactionPolicy.ALLOWED) { "unsupported reaction" }
    }
}

/** A small, fixed set: enough to answer, not a keyboard. INITIAL PRODUCT DEFAULT. */
object ReactionPolicy {
    val ALLOWED: List<String> = listOf("❤️", "👍", "😂", "😮", "😢", "🙏")
}

/**
 * What the sender did to the message after sending it. The *fact*; whether other
 * phones know it is the outbox's business.
 */
sealed interface MessageState {
    data object Active : MessageState

    /**
     * The sender asked for it to be removed for everyone. Locally it is a tombstone at
     * once; other phones learn only when a backend carries the request (docs/adr/0030).
     */
    data class DeletedBySender(val at: Instant) : MessageState
}

/**
 * A text message: who, where, when, what — and the synchronisation facts a backend
 * will fill in. No position, no place, no name, no attachment (docs/adr/0029).
 */
data class Message(
    val id: MessageId,
    val conversationId: ConversationId,
    val senderId: AccountId,
    val createdAt: Instant,
    val body: String,
    /** Deterministic local order: assigned by the conversation record on insertion; never global. */
    val localSequence: Long,
    val operationId: OperationId,
    val state: MessageState = MessageState.Active,
    val delivery: DeliveryState = DeliveryState.LocalPending,
    val retryCount: Int = 0,
    val revision: Int = 0,
    val editedAt: Instant? = null,
    val reactions: List<Reaction> = emptyList(),
    /** Assigned by the backend; when both exist, [serverSequence] is the canonical order. */
    val serverSequence: Long? = null,
    val serverCreatedAt: Instant? = null
) {
    init {
        require(body.length <= MessagePolicy.HARD_MAX_LENGTH) { "body exceeds the hard maximum" }
        require((revision > 0) == (editedAt != null)) { "editedAt accompanies a revision and nothing else" }
        require(retryCount >= 0 && revision >= 0 && localSequence >= 0)
        require(reactions.map { it.accountId }.toSet().size == reactions.size) { "one reaction per person" }
    }

    val isDeleted: Boolean get() = state is MessageState.DeletedBySender

    /** A printed message never carries its words: a crash report or a debug line is not a place for them. */
    override fun toString(): String =
        "Message(id=${id.value}, conversation=${conversationId.value}, sender=${senderId.value}, seq=$localSequence, state=$state, delivery=$delivery, body=[${body.codePointCount(0, body.length)} chars])"
}

/**
 * Text validation and normalisation. INITIAL PRODUCT DEFAULTS — the limit is a
 * product choice for a family app, not a protocol constant.
 */
data class MessagePolicy(val maxLength: Int = DEFAULT_MAX_LENGTH) {
    init {
        require(maxLength in 1..HARD_MAX_LENGTH)
    }

    sealed interface Result {
        data class Valid(val body: String) : Result
        data object Blank : Result
        data class TooLong(val length: Int, val max: Int) : Result
    }

    /**
     * Trims the ends, folds CRLF/CR to LF, keeps LF and TAB, drops every other C0/C1
     * control character and the bidi overrides and isolates (they are how text is made
     * to lie), and leaves ordinary text — every script, every emoji sequence, joiners
     * and variation selectors included — exactly as typed.
     */
    fun normalize(raw: String): String {
        val folded = raw.replace("\r\n", "\n").replace('\r', '\n')
        val kept = StringBuilder(folded.length)
        var i = 0
        while (i < folded.length) {
            val cp = folded.codePointAt(i)
            val control = Character.isISOControl(cp) && cp != '\n'.code && cp != '\t'.code
            val bidi = cp in BIDI_OVERRIDES || cp in BIDI_ISOLATES
            if (!control && !bidi) kept.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return kept.toString().trim()
    }

    fun validate(raw: String): Result {
        val body = normalize(raw)
        if (body.isEmpty()) return Result.Blank
        val length = body.codePointCount(0, body.length)
        if (length > maxLength) return Result.TooLong(length, maxLength)
        return Result.Valid(body)
    }

    companion object {
        const val DEFAULT_MAX_LENGTH = 2000

        /** The most a stored body may ever hold, whatever the policy says: bounds the codec. */
        const val HARD_MAX_LENGTH = 10_000
        val InitialDefaults = MessagePolicy()

        /** LRE, RLE, PDF, LRO, RLO and LRI, RLI, FSI, PDI. */
        private val BIDI_OVERRIDES = 0x202A..0x202E
        private val BIDI_ISOLATES = 0x2066..0x2069
    }
}

/** What the person has typed and not sent. Local, owner-scoped, never a message, never an event (docs/adr/0029). */
data class Draft(
    val conversationId: ConversationId,
    val text: String,
    val updatedAt: Instant
) {
    init {
        require(text.isNotEmpty() && text.length <= MessagePolicy.HARD_MAX_LENGTH)
    }

    /** Printed without its text, for the same reason as [Message]. */
    override fun toString(): String = "Draft(conversation=${conversationId.value}, text=[${text.length} chars], updatedAt=$updatedAt)"
}
