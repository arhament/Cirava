package com.cirava.contract.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * The assistant over Cirava's own API (docs/adr/0049).
 *
 * The answer has two halves that the app must never merge. [AskAssistantResponse.text] is the
 * model's wording. [AskAssistantResponse.cards] are the records the services returned while the
 * question was being answered — locations, trips, check-ins, alerts, events, tasks — copied from the
 * service's own values with the time they were read. The app shows the cards as the facts and the
 * text as the assistant's, so a sentence that gets a number wrong cannot make the screen wrong.
 *
 * The server keeps no conversation: the phone sends the turns it wants considered with every question.
 */
@Serializable
data class AskAssistantRequest(
    val circleId: String,
    /** Oldest first; the last one is the question. At most 12, each at most 2 000 characters. */
    val messages: List<AssistantMessageDto>,
    /**
     * The person's own labels for members of this circle, account id → label, used for this question
     * only and stored nowhere. Accounts have no names on the server yet (recovery finding R11).
     */
    val labels: Map<String, String> = emptyMap(),
    /** The person's IANA time zone, so times in the answer are theirs. UTC when absent. */
    val timeZone: String? = null
)

@Serializable
data class AssistantMessageDto(
    /** [AssistantRoles]. */
    val role: String,
    val text: String
)

object AssistantRoles {
    const val PERSON = "person"
    const val ASSISTANT = "assistant"
}

@Serializable
data class AskAssistantResponse(
    val text: String,
    /** [AssistantOutcomes]. Anything other than `answered` is shown as what it is. */
    val outcome: String,
    /** Whether any Cirava tool was consulted. False means the text was not checked against the circle. */
    val grounded: Boolean,
    val cards: List<AssistantCardDto>,
    val model: String,
    @Serializable(InstantIso::class) val answeredAt: Instant
)

object AssistantOutcomes {
    const val ANSWERED = "answered"
    /** The model declined. Its text, if any, is shown; nothing is substituted. */
    const val REFUSED = "refused"
    /** Stopped before a final answer (the tool-round bound, or the output limit). */
    const val INCOMPLETE = "incomplete"
}

/**
 * One authoritative record. [ref] is how the text may point at it ("c3"); [asOf] is when the
 * service was read for it, which is not the same as when the thing itself happened.
 */
@Serializable
sealed interface AssistantCardDto {
    val ref: String
    val asOf: Instant

    @Serializable @SerialName("memberLocation")
    data class MemberLocation(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val accountId: String,
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float? = null,
        @Serializable(InstantIso::class) val capturedAt: Instant,
        /** Live / Recent / Aging / Stale, classified by the server at [asOf]; the app re-classifies. */
        val freshness: String,
        val approximate: Boolean,
        val mocked: Boolean
    ) : AssistantCardDto

    @Serializable @SerialName("memberUnavailable")
    data class MemberUnavailable(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val accountId: String,
        /** `NotShared` or `NeverPublished` — the one reason a fellow member is entitled to. */
        val reason: String
    ) : AssistantCardDto

    @Serializable @SerialName("trip")
    data class Trip(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val tripId: String,
        val travellerId: String,
        val state: String,
        val destinationLabel: String,
        @Serializable(InstantIso::class) val etaAt: Instant? = null,
        @Serializable(InstantIso::class) val etaComputedAt: Instant? = null,
        @Serializable(InstantIso::class) val updatedAt: Instant
    ) : AssistantCardDto

    @Serializable @SerialName("checkIn")
    data class CheckIn(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val sessionId: String,
        val subjectId: String,
        val kind: String,
        val state: String,
        @Serializable(InstantIso::class) val expectedUntil: Instant
    ) : AssistantCardDto

    @Serializable @SerialName("alert")
    data class Alert(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val alertId: String,
        val subjectId: String,
        /** HelpRequested / MissedCheckIn / RouteDeviation. */
        val reason: String,
        val state: String,
        @Serializable(InstantIso::class) val raisedAt: Instant
    ) : AssistantCardDto

    @Serializable @SerialName("event")
    data class Event(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val gatheringId: String,
        val title: String,
        @Serializable(InstantIso::class) val startsAt: Instant,
        @Serializable(InstantIso::class) val endsAt: Instant? = null
    ) : AssistantCardDto

    @Serializable @SerialName("task")
    data class Task(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val taskId: String,
        val title: String,
        val state: String,
        @Serializable(InstantIso::class) val dueAt: Instant? = null,
        val assigneeId: String? = null
    ) : AssistantCardDto

    /** Nothing has been created. It exists only if the person confirms it before [expiresAt]. */
    @Serializable @SerialName("proposedTask")
    data class ProposedTask(
        override val ref: String,
        @Serializable(InstantIso::class) override val asOf: Instant,
        val proposalId: String,
        val title: String,
        val notes: String? = null,
        @Serializable(InstantIso::class) val dueAt: Instant? = null,
        @Serializable(InstantIso::class) val expiresAt: Instant
    ) : AssistantCardDto
}

/** Whether this deployment has an assistant at all, so no screen offers one it lacks. */
@Serializable
data class AssistantStatusResponse(val available: Boolean, val model: String? = null)

/** The bounds of docs/adr/0049 decision 6, shared so the phone never sends what the server refuses. */
object AssistantLimits {
    const val MAX_MESSAGES = 12
    const val MAX_MESSAGE_CHARS = 2_000
    const val MAX_LABELS = 50
    const val MAX_LABEL_CHARS = 40
    const val MAX_TOOL_ROUNDS = 6
    const val ASKS_PER_HOUR = 20L
    const val AUDIT_RETENTION_DAYS = 30L
}

object AssistantReasons {
    const val NOT_CONFIGURED = "AssistantNotConfigured"
    const val PROVIDER_FAILED = "AssistantProviderFailed"
    const val PROPOSAL_NOT_FOUND = "AssistantProposalNotFound"
}
