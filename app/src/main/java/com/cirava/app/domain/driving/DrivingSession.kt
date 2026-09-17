package com.cirava.app.domain.driving

import com.cirava.app.domain.identity.AccountId
import java.time.Duration
import java.time.Instant

/** Provisional (UUID) until a backend assigns the durable identifier. */
@JvmInline
value class DrivingSessionId(val value: String) {
    init {
        require(value.isNotBlank()) { "DrivingSessionId must not be blank" }
    }
}

/**
 * How a session came to exist. Only one way exists today: the person tapped "Start
 * driving". A system-suggested or system-confirmed start would be a different value,
 * never folded into this one (docs/adr/0023).
 */
enum class DrivingStartMode {
    UserStarted
}

enum class DrivingSessionState {
    Active,

    /** The person ended it. Terminal. */
    Completed,

    /**
     * Nothing was observed for longer than [DrivingAbandonPolicy.idleAfter] and the person
     * never ended it: Cirava stopped claiming anything about it. Terminal.
     */
    Abandoned;

    val isTerminal: Boolean get() = this != Active
}

/**
 * What a session keeps of its evidence: counts and a peak, never a sample. A route,
 * a position or a speed trace is exactly what this record must not become
 * (docs/adr/0025).
 */
data class EvidenceSummary(
    val sampleCount: Int = 0,
    /** Samples that were fresh, precise and not mocked when they arrived. */
    val usableSampleCount: Int = 0,
    /** Seconds covered by consecutive usable samples at Sustained or Elevated movement. */
    val movingSeconds: Long = 0,
    val peakMovement: MovementLevel? = null,
    val lastEvidenceAt: Instant? = null
) {
    init {
        require(sampleCount >= 0 && usableSampleCount in 0..sampleCount && movingSeconds >= 0)
    }
}

/** Counts of the two observable interaction facts, with the honest caveat carried by the UI. */
data class InteractionSummary(
    val appOpened: Int = 0,
    val screenOn: Int = 0,
    val lastInteractionAt: Instant? = null
) {
    init {
        require(appOpened >= 0 && screenOn >= 0)
    }

    val total: Int get() = appOpened + screenOn
}

/**
 * A driving session: the person said they are driving, and Cirava observed what it
 * could while it was open. It has no circle of its own — who may see it is a separate
 * consent, [DrivingShareGrant] — and no position.
 */
data class DrivingSession(
    val id: DrivingSessionId,
    val subject: AccountId,
    val startMode: DrivingStartMode,
    val startedAt: Instant,
    val state: DrivingSessionState = DrivingSessionState.Active,
    val endedAt: Instant? = null,
    val evidence: EvidenceSummary = EvidenceSummary(),
    val interactions: InteractionSummary = InteractionSummary()
) {
    init {
        require(state.isTerminal == (endedAt != null)) { "endedAt accompanies a terminal state and nothing else" }
        if (endedAt != null) require(!endedAt.isBefore(startedAt)) { "A session cannot end before it started" }
    }

    fun elapsedAt(now: Instant): Duration = Duration.between(startedAt, endedAt ?: now).let { if (it.isNegative) Duration.ZERO else it }

    /** The last moment Cirava knew anything about this session: evidence, interaction, or the start itself. */
    val lastObservedAt: Instant
        get() = listOfNotNull(startedAt, evidence.lastEvidenceAt, interactions.lastInteractionAt).max()
}

/** The session state machine. Nothing leaves a terminal state; the table in DrivingStateMachineTest is the contract. */
object DrivingSessionTransitions {
    private val allowed: Map<DrivingSessionState, Set<DrivingSessionState>> = mapOf(
        DrivingSessionState.Active to setOf(DrivingSessionState.Completed, DrivingSessionState.Abandoned),
        DrivingSessionState.Completed to emptySet(),
        DrivingSessionState.Abandoned to emptySet()
    )

    fun canTransition(from: DrivingSessionState, to: DrivingSessionState): Boolean = to in allowed.getValue(from)
}

/**
 * Derives "abandoned" from the clock, like a safety deadline: an Active session with
 * nothing observed for [idleAfter] is abandoned on the next evaluation. Recorded once
 * by the service; never scheduled (docs/adr/0024).
 *
 * INITIAL POLICY DEFAULT — SUBJECT TO UX VALIDATION.
 */
data class DrivingAbandonPolicy(val idleAfter: Duration = Duration.ofHours(2)) {
    init {
        require(!idleAfter.isZero && !idleAfter.isNegative)
    }

    fun isAbandoned(session: DrivingSession, now: Instant): Boolean =
        session.state == DrivingSessionState.Active && !now.isBefore(session.lastObservedAt.plus(idleAfter))

    companion object {
        val InitialDefaults = DrivingAbandonPolicy()
    }
}
