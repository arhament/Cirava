package com.cirava.app.features.safety

import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetyError
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.features.circles.CircleCopy
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Every sentence the safety screens say. Calm, specific, and never more certain than
 * the system is: nothing here claims anyone was told, reached, or found.
 */
object SafetyCopy {

    /** What the app can truthfully promise about reaching other people. Shown wherever an audience is implied. */
    const val REMOTE_LIMITATION =
        "Alerts are recorded on this phone. Cirava can't yet deliver them to anyone else's phone — if you need someone now, tell them directly."

    const val HELP_RECORDED = "Help requested — recorded on this phone. Cirava can't reach anyone else's phone yet; contact someone directly."

    const val EMERGENCY_LINE =
        "If you're in immediate danger, call your local emergency number. Cirava does not contact emergency services."

    /** The help dialog when the last circle that could be asked has gone while it was open. */
    const val NO_AUDIENCE_FOR_HELP =
        "You're no longer in a circle that could be asked. Nothing was recorded. If you need someone now, contact them directly."

    /** The help dialog when the circle the person chose has gone while it was open. */
    const val CHOSEN_CIRCLE_GONE = "The circle you chose is no longer available. Pick another, or close this."

    /** The person's own short time (7:05 PM or 19:05), in their locale and zone at the moment of rendering. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant.atZone(zone))

    fun duration(d: Duration): String {
        val minutes = d.toMinutes()
        return when {
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }

    /** "Ends in 42 min", or the honest past tense once it has passed. */
    fun remaining(session: SafetySession, now: Instant): String {
        val left = session.remainingAt(now)
        if (left.isZero) return "Time is up — confirm you're okay"
        val wholeMinutes = Duration.ofMinutes((left.seconds + 59) / 60)
        return "Ends in ${duration(wholeMinutes)}"
    }

    fun kind(kind: SafetySessionKind): String = when (kind) {
        SafetySessionKind.CheckIn -> "Check-in"
        is SafetySessionKind.Journey -> "Heading to ${kind.destinationLabel}"
    }

    fun sessionState(state: SafetySessionState): String = when (state) {
        SafetySessionState.Active -> "Running"
        SafetySessionState.Completed -> "Confirmed okay"
        SafetySessionState.Cancelled -> "Cancelled"
        SafetySessionState.Missed -> "Not confirmed in time"
    }

    /** A line for an ended session in the recent list. */
    fun sessionSummary(session: SafetySession, circleName: String? = null): String {
        val who = circleName?.let { " · $it" } ?: ""
        return "${kind(session.kind)}$who · ${sessionState(session.state)} · ${time(session.expectedUntil)}"
    }

    fun alertTitle(row: AlertRow): String = when (row.alert.cause) {
        is SafetyAlertCause.MissedCheckIn ->
            if (row.isMine) "You didn't confirm in time" else "Someone in ${row.circleName} didn't confirm they're okay"
        SafetyAlertCause.HelpRequested ->
            if (row.isMine) "You asked ${row.circleName} for help" else "Someone in ${row.circleName} asked for help"
    }

    fun alertState(alert: SafetyAlert): String = when (alert.state) {
        SafetyAlertState.Open -> "Open — nobody has acknowledged it yet"
        SafetyAlertState.Acknowledged -> "Acknowledged by ${alert.acknowledgements.size} ${if (alert.acknowledgements.size == 1) "person" else "people"}"
        SafetyAlertState.Resolved -> when (alert.resolution) {
            SafetyAlertResolution.ConfirmedOkay -> "Resolved — confirmed okay at ${time(alert.resolvedAt!!)}"
            SafetyAlertResolution.Withdrawn -> "Withdrawn at ${time(alert.resolvedAt!!)}"
            null -> "Resolved"
        }
    }

    /** The honest delivery line: who would be told, and that nobody has been. */
    fun delivery(alert: SafetyAlert): String {
        val awaiting = alert.deliveries.values.count { it == DeliveryStatus.AwaitingRemoteCapability }
        val acknowledged = alert.deliveries.values.count { it == DeliveryStatus.Acknowledged }
        val total = alert.deliveries.size
        if (total == 0) return "Nobody else is in this circle yet, so there is nobody to tell."
        val people = if (total == 1) "1 person" else "$total people"
        val parts = mutableListOf("$people in the circle")
        if (acknowledged > 0) parts += "$acknowledged acknowledged on this phone"
        if (awaiting > 0) parts += "$awaiting not reachable from this phone (no remote delivery yet)"
        return parts.joinToString(" · ")
    }

    /** When the miss was found long after it was due, say so rather than pretending it was instant. */
    fun missedGap(session: SafetySession): String? {
        val observed = session.missedObservedAt ?: return null
        val gap = Duration.between(session.expectedUntil, observed)
        return if (gap < Duration.ofMinutes(2)) null
        else "Due at ${time(session.expectedUntil)}; this phone noticed at ${time(observed)} (${duration(Duration.ofMinutes(gap.toMinutes()))} later — Cirava was not open to notice sooner)."
    }

    fun error(error: SafetyError): String = when (error) {
        SafetyError.SessionNotFound -> "There's nothing to confirm right now."
        SafetyError.AlertNotFound -> "That alert no longer exists."
        SafetyError.CircleNotFound -> "That circle no longer exists."
        is SafetyError.Denied -> "You can't do that: ${CircleCopy.denial(error.reason)}."
        is SafetyError.InvalidSessionTransition -> "That check-in already ended (${sessionState(error.from).lowercase()})."
        is SafetyError.InvalidAlertTransition -> "That alert is already resolved."
        is SafetyError.InvalidInput -> error.message
        SafetyError.SessionAlreadyActive -> "You already have a check-in running. Confirm or cancel it first."
        SafetyError.StorageUnavailable -> "Safety records can't be saved on this phone right now."
    }
}
