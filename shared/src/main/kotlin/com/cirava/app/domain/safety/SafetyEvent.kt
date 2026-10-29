package com.cirava.app.domain.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Instant

/**
 * The audit contract for safety changes, in the shape of `CircleEvent`: identifiers
 * and times only — never a note, a label, a position or a name. Appended to the
 * repository after the service authorized the change; the notification pipeline
 * turns each one into recipient-addressed events (docs/adr/0019, 0022).
 *
 * [subject] is the person the safety workflow is about; [audience] the circle that
 * may see it.
 */
sealed interface SafetyEvent {
    val subject: AccountId
    val audience: CircleId
    val at: Instant

    data class SessionStarted(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val sessionId: SafetySessionId
    ) : SafetyEvent

    data class SessionCompleted(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val sessionId: SafetySessionId
    ) : SafetyEvent

    data class SessionCancelled(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val sessionId: SafetySessionId
    ) : SafetyEvent

    /** [at] is when the miss was observed; [deadline] is when it actually happened. */
    data class SessionMissed(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val sessionId: SafetySessionId,
        val alertId: SafetyAlertId,
        val deadline: Instant
    ) : SafetyEvent

    data class HelpRequested(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val alertId: SafetyAlertId
    ) : SafetyEvent

    data class AlertAcknowledged(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val alertId: SafetyAlertId,
        val by: AccountId
    ) : SafetyEvent

    data class AlertResolved(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val alertId: SafetyAlertId,
        val resolution: SafetyAlertResolution
    ) : SafetyEvent

    /** A watched journey left its route (docs/adr/0047). [at] is when the phone was sure, not when it first drifted. */
    data class RouteDeviated(
        override val subject: AccountId,
        override val audience: CircleId,
        override val at: Instant,
        val sessionId: SafetySessionId,
        val alertId: SafetyAlertId
    ) : SafetyEvent
}
