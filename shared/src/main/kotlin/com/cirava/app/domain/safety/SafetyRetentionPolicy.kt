package com.cirava.app.domain.safety

import java.time.Duration
import java.time.Instant

/**
 * Minimum retention: everything still open stays; what ended is kept briefly so
 * "what happened last night" is answerable, then dropped. Applied on every load and
 * write, so the store never grows into a safety history (docs/adr/0021).
 *
 * INITIAL DEFAULTS — SUBJECT TO UX VALIDATION.
 */
data class SafetyRetentionPolicy(
    val keepEndedFor: Duration = Duration.ofDays(7),
    val maxRecords: Int = 50
) {
    init {
        require(!keepEndedFor.isNegative && maxRecords >= 1)
    }

    fun apply(sessions: List<SafetySession>, alerts: List<SafetyAlert>, now: Instant): Pair<List<SafetySession>, List<SafetyAlert>> {
        val cutoff = now.minus(keepEndedFor)
        val keptAlerts = alerts
            .filter { it.state != SafetyAlertState.Resolved || !it.resolvedAt!!.isBefore(cutoff) }
            .sortedByDescending { it.createdAt }
            .take(maxRecords)
        val referenced = keptAlerts.mapNotNull { (it.cause as? SafetyAlertCause.MissedCheckIn)?.sessionId }.toSet()
        // A Missed session lives exactly as long as its alert: when the alert goes (age or cap),
        // the session goes with it, so nothing can ever look like a miss that was never raised.
        val keptSessions = sessions
            .filter {
                when (it.state) {
                    SafetySessionState.Active -> true
                    SafetySessionState.Missed -> it.id in referenced
                    else -> !it.endedAt!!.isBefore(cutoff)
                }
            }
            .sortedByDescending { it.createdAt }
            .take(maxRecords)
        return keptSessions to keptAlerts
    }

    companion object {
        val InitialDefaults = SafetyRetentionPolicy()
    }
}
