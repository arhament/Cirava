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
        val keptSessions = sessions
            .filter { it.state == SafetySessionState.Active || it.id in referenced || !it.endedAt!!.isBefore(cutoff) }
            .sortedByDescending { it.createdAt }
            .take(maxRecords)
        return keptSessions to keptAlerts
    }

    companion object {
        val InitialDefaults = SafetyRetentionPolicy()
    }
}
