package com.cirava.app.domain.safety

import java.time.Duration
import java.time.Instant

/**
 * When a check-in that watches a trip should give up waiting (Phase 18, 18-A; recovery audit).
 *
 * The trip's own ETA plus a margin, because an ETA is an estimate and traffic is not an emergency:
 * a family told "she missed her check-in" ten minutes into a jam learns to ignore the alert that one
 * day matters. Without an ETA (none computed yet) the margin runs from a default journey length
 * instead of from nothing. Always inside the bounds every check-in has ([SafetySession.MIN_DURATION],
 * [SafetySession.MAX_DURATION]).
 *
 * INITIAL POLICY DEFAULTS — SUBJECT TO UX VALIDATION.
 */
object TripWatchPolicy {
    val MARGIN: Duration = Duration.ofMinutes(30)
    val WITHOUT_ETA: Duration = Duration.ofHours(1)

    fun expectedUntil(now: Instant, etaArrival: Instant?): Instant {
        val base = etaArrival?.takeIf { it.isAfter(now) } ?: now.plus(WITHOUT_ETA)
        val wanted = base.plus(MARGIN)
        val earliest = now.plus(SafetySession.MIN_DURATION)
        val latest = now.plus(SafetySession.MAX_DURATION)
        return when {
            wanted.isBefore(earliest) -> earliest
            wanted.isAfter(latest) -> latest
            else -> wanted
        }
    }

    /** The destination as a journey label: the person's own destination name, within the label limit. */
    fun label(destination: String): String = destination.trim().ifEmpty { "My destination" }.take(SafetySession.MAX_LABEL_LENGTH)
}
