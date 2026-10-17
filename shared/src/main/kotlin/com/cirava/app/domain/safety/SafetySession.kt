package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Duration
import java.time.Instant

/** Provisional (UUID) until a backend assigns the durable identifier. */
@JvmInline
value class SafetySessionId(val value: String) {
    init {
        require(value.isNotBlank()) { "SafetySessionId must not be blank" }
    }
}

/**
 * What the person is asking to be checked on. A journey is a check-in with a label
 * the person typed — never a place, a coordinate or an address. Cirava does not know
 * whether anyone arrived anywhere (docs/adr/0019).
 */
sealed interface SafetySessionKind {
    data object CheckIn : SafetySessionKind

    data class Journey(val destinationLabel: String) : SafetySessionKind {
        init {
            require(destinationLabel.isNotBlank()) { "A journey needs a label" }
            require(destinationLabel.length <= SafetySession.MAX_LABEL_LENGTH) { "Journey label too long" }
        }
    }
}

enum class SafetySessionState {
    /** Running; the person has not confirmed yet and the deadline has not been recorded as passed. */
    Active,

    /** The person confirmed they are okay before the deadline. Terminal. */
    Completed,

    /** The person withdrew the request before the deadline. Terminal. */
    Cancelled,

    /**
     * The deadline passed without confirmation and this device recorded it. Terminal:
     * a late "I'm okay" resolves the *alert* the miss created, it never rewrites the
     * session into a completion that did not happen.
     */
    Missed;

    val isTerminal: Boolean get() = this != Active
}

/**
 * "Check on me if I haven't confirmed by then." One person, one audience circle, one
 * deadline. Carries no position and no history: who may see where the subject is
 * remains the location-sharing grant's decision (docs/adr/0012, 0019).
 *
 * [missedObservedAt] is when *this device* found the deadline had passed. Without a
 * backend there is no other clock that could notice, so the gap between
 * [expectedUntil] and [missedObservedAt] is real and is shown, not hidden.
 */
/**
 * What a session watches for its own completion. At most one thing, because two sources of truth for
 * "did they get there" means the first to answer silently wins.
 */
sealed interface SafetyWatch {
    /**
     * A saved place on the subject's own phone, named by id.
     *
     * The id and nothing else. The device owns the coordinate, evaluates its own geofence and
     * publishes `PlaceEntered` naming the place (docs/adr/0046, gap C) — so a session can say "she is
     * heading home" without anything outside her phone learning where home is.
     */
    data class ArrivingAtPlace(val placeId: String) : SafetyWatch {
        init { require(placeId.isNotBlank()) { "A watched place needs an id" } }
    }

    /**
     * A Phase 14 trip. The trip already holds the destination, the ETA, the ETA's honesty and the
     * progress, so a monitored journey reuses all of it instead of growing a second idea of where
     * somebody was going.
     */
    data class Trip(val tripId: String) : SafetyWatch {
        init { require(tripId.isNotBlank()) { "A watched trip needs an id" } }
    }
}

data class SafetySession(
    val id: SafetySessionId,
    val subject: AccountId,
    val audience: CircleId,
    val kind: SafetySessionKind,
    val note: String?,
    val createdAt: Instant,
    val expectedUntil: Instant,
    val state: SafetySessionState = SafetySessionState.Active,
    val endedAt: Instant? = null,
    val missedObservedAt: Instant? = null,
    /**
     * What ends this session by itself, if anything (Phase 18).
     *
     * Before this there were three ways out — the person says they are fine, they cancel, or the
     * deadline passes and the sweep calls it Missed — and no way to end by *arriving*. That is the
     * one that matters most: a check-in still open after somebody gets home is a check-in about to
     * raise an alert about nothing.
     */
    val watching: SafetyWatch? = null
) {
    init {
        require(expectedUntil.isAfter(createdAt)) { "A safety session must end after it starts" }
        require(note == null || (note.isNotBlank() && note.length <= MAX_NOTE_LENGTH)) { "Invalid note" }
        require(state.isTerminal == (endedAt != null)) { "endedAt accompanies a terminal state and nothing else" }
        require((state == SafetySessionState.Missed) == (missedObservedAt != null)) { "missedObservedAt accompanies Missed and nothing else" }
        if (endedAt != null) require(!endedAt.isBefore(createdAt)) { "A session cannot end before it started" }
        if (missedObservedAt != null) require(!missedObservedAt.isBefore(expectedUntil)) { "A miss cannot be observed before the deadline" }
    }

    fun remainingAt(now: Instant): Duration = Duration.between(now, expectedUntil).let { if (it.isNegative) Duration.ZERO else it }

    companion object {
        const val MAX_NOTE_LENGTH = 120
        const val MAX_LABEL_LENGTH = 60

        /** INITIAL POLICY DEFAULTS — SUBJECT TO UX VALIDATION. Bounds on how long a person may ask to be checked on. */
        val MIN_DURATION: Duration = Duration.ofMinutes(5)
        val MAX_DURATION: Duration = Duration.ofHours(24)
    }
}

/**
 * The session state machine. Every edge not listed is invalid, and the exhaustive
 * table in SafetyStateMachineTest is the contract. Nothing leaves a terminal state.
 */
object SafetySessionTransitions {
    private val allowed: Map<SafetySessionState, Set<SafetySessionState>> = mapOf(
        SafetySessionState.Active to setOf(SafetySessionState.Completed, SafetySessionState.Cancelled, SafetySessionState.Missed),
        SafetySessionState.Completed to emptySet(),
        SafetySessionState.Cancelled to emptySet(),
        SafetySessionState.Missed to emptySet()
    )

    fun canTransition(from: SafetySessionState, to: SafetySessionState): Boolean = to in allowed.getValue(from)
}

/**
 * Derives what a session *is* from the clock, so a passed deadline is a fact on every
 * read rather than something a timer had to fire for (the same shape as
 * `CircleLifecyclePolicy`). Recording the miss — and raising the alert — is the
 * service's job, once, under its lock.
 */
object SafetySessionPolicy {
    fun isPastDeadline(session: SafetySession, now: Instant): Boolean =
        session.state == SafetySessionState.Active && !now.isBefore(session.expectedUntil)

    fun evaluate(session: SafetySession, now: Instant): SafetySessionState =
        if (isPastDeadline(session, now)) SafetySessionState.Missed else session.state
}
