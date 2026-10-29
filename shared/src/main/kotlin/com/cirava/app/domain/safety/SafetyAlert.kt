package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

@JvmInline
value class SafetyAlertId(val value: String) {
    init {
        require(value.isNotBlank()) { "SafetyAlertId must not be blank" }
    }
}

/** Why an alert exists. A reference to the session, never its contents. */
sealed interface SafetyAlertCause {
    data class MissedCheckIn(val sessionId: SafetySessionId) : SafetyAlertCause
    data object HelpRequested : SafetyAlertCause

    /** A watched journey left the route it set out on (docs/adr/0047). Names its session, like a miss. */
    data class RouteDeviation(val sessionId: SafetySessionId) : SafetyAlertCause
}

/** The session a cause came from, for the causes that have one. One definition, not a cast per call site. */
val SafetyAlertCause.sessionId: SafetySessionId?
    get() = when (this) {
        is SafetyAlertCause.MissedCheckIn -> sessionId
        is SafetyAlertCause.RouteDeviation -> sessionId
        SafetyAlertCause.HelpRequested -> null
    }

enum class SafetyAlertState {
    /** Nobody in the audience has acted on it yet. */
    Open,

    /** At least one audience member said "I've seen this". Still needs the subject to resolve it. */
    Acknowledged,

    /** The subject said they are okay, or withdrew the request. Terminal. */
    Resolved;

    val isTerminal: Boolean get() = this == Resolved
}

/** Only the subject can say how it ended: nobody else can know they are okay. */
enum class SafetyAlertResolution {
    ConfirmedOkay,
    Withdrawn
}

data class Acknowledgement(val by: AccountId, val at: Instant)

/**
 * What Cirava can truthfully say about one audience member receiving an alert.
 *
 * Today only [AwaitingRemoteCapability] and [Acknowledged] are ever produced: there is
 * no backend and no push, so nothing on this phone can reach another phone
 * (docs/adr/0021). [Sent], [Delivered] and [Failed] are the vocabulary of the
 * `SafetySyncGateway` that will exist when it does — declared so the UI never has to
 * invent words later, never set by anything today.
 */
enum class DeliveryStatus {
    AwaitingRemoteCapability,
    Sent,
    Delivered,
    Failed,
    Acknowledged,

    /**
     * Recorded, not yet attempted (Phase 18, 18-C).
     *
     * Written before an emergency-contact send so that a process dying mid-escalation leaves the
     * intent behind: a send with no row is indistinguishable from never having tried. It is not a
     * claim that anything was carried, and it must never be presented as one.
     *
     * **Appended at the end on purpose.** `StoredSafetyCodec` persists this enum by ordinal, so
     * inserting a value anywhere else would silently reinterpret every delivery already on a phone.
     */
    Pending
}

/**
 * Something that needs the audience's attention: a missed check-in or a request for
 * help. Identifiers, times and states only — no message, no position.
 *
 * Acknowledging is the audience's act; resolving is the subject's. A repeated
 * acknowledgement by the same person changes nothing (docs/adr/0019).
 */
data class SafetyAlert(
    val id: SafetyAlertId,
    val subject: AccountId,
    val audience: CircleId,
    val cause: SafetyAlertCause,
    val createdAt: Instant,
    val state: SafetyAlertState = SafetyAlertState.Open,
    val acknowledgements: List<Acknowledgement> = emptyList(),
    val resolvedAt: Instant? = null,
    val resolution: SafetyAlertResolution? = null,
    /** One entry per audience member at creation. The subject is never in it. */
    val deliveries: Map<AccountId, DeliveryStatus> = emptyMap()
) {
    init {
        require((state == SafetyAlertState.Resolved) == (resolvedAt != null)) { "resolvedAt accompanies Resolved and nothing else" }
        require((state == SafetyAlertState.Resolved) == (resolution != null)) { "resolution accompanies Resolved and nothing else" }
        require(state != SafetyAlertState.Acknowledged || acknowledgements.isNotEmpty()) { "Acknowledged needs an acknowledgement" }
        require(acknowledgements.none { it.by == subject }) { "the subject cannot acknowledge their own alert" }
        require(acknowledgements.map { it.by }.toSet().size == acknowledgements.size) { "one acknowledgement per person" }
        require(subject !in deliveries) { "the subject is not an audience member" }
        if (resolvedAt != null) require(!resolvedAt.isBefore(createdAt)) { "An alert cannot resolve before it was created" }
    }

    fun acknowledgedBy(account: AccountId): Boolean = acknowledgements.any { it.by == account }
}

/** The alert state machine. Acknowledged → Acknowledged is a second person, not a transition. */
object SafetyAlertTransitions {
    private val allowed: Map<SafetyAlertState, Set<SafetyAlertState>> = mapOf(
        SafetyAlertState.Open to setOf(SafetyAlertState.Acknowledged, SafetyAlertState.Resolved),
        SafetyAlertState.Acknowledged to setOf(SafetyAlertState.Acknowledged, SafetyAlertState.Resolved),
        SafetyAlertState.Resolved to emptySet()
    )

    fun canTransition(from: SafetyAlertState, to: SafetyAlertState): Boolean = to in allowed.getValue(from)
}

/**
 * Why an alert exists, without the session it names: what a person outside the circle (an emergency
 * contact) and a notification need to say the right thing. Exhaustive over [SafetyAlertCause].
 */
enum class SafetyAlertReason {
    HelpRequested,
    MissedCheckIn,
    RouteDeviation;

    companion object {
        fun of(cause: SafetyAlertCause): SafetyAlertReason = when (cause) {
            SafetyAlertCause.HelpRequested -> HelpRequested
            is SafetyAlertCause.MissedCheckIn -> MissedCheckIn
            is SafetyAlertCause.RouteDeviation -> RouteDeviation
        }
    }
}
