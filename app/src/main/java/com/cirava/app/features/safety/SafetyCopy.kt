package com.cirava.app.features.safety

import com.cirava.app.domain.identity.PersonNames
import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.plural
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.res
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
 *
 * Chooses the sentence; `res/values/strings.xml` holds its words (docs/l10n/localization-plan.md).
 */
object SafetyCopy {

    /**
     * What the app can truthfully promise about reaching other people — which changed in Phase 16 and
     * must therefore stop being a constant (docs/adr/0045).
     *
     * These sentences said "Cirava can't yet deliver them to anyone else's phone". That was exactly
     * true while `SafetySyncGateway` had no implementation, and became a **lie** the moment one
     * existed. A safety screen that understates what happened is as dishonest as one that overstates
     * it: somebody told nobody had been reached might not call the person they should have.
     *
     * So both now take the alert and read what the server actually said. `AwaitingRemoteCapability`
     * is the absence of an answer, so an alert where nothing has been attempted keeps the old
     * sentence, and one the server accepted says so instead.
     */
    /**
     * The standing sentence about reaching other people, shown wherever an audience is implied.
     *
     * Null when there is nothing to warn about: with delivery available the honest thing is to say
     * nothing extra rather than to find a different caveat, because the screen already shows what
     * actually happened per person.
     */
    fun remoteLimitation(remoteDeliveryAvailable: Boolean): UiText? =
        if (remoteDeliveryAvailable) null else res(R.string.safety_copy_remote_limitation)

    /** What to say the moment help is asked for. Reads what the server actually answered, per person. */
    fun helpRecorded(alert: SafetyAlert?): UiText = when {
        alert == null || alert.deliveries.isEmpty() ||
            alert.deliveries.values.all { it == DeliveryStatus.AwaitingRemoteCapability } ->
            res(R.string.safety_copy_help_recorded_here)
        else -> res(R.string.safety_copy_help_sent)
    }

    /**
     * What happened to "let them see where I am" (5 Dec 2026). Says exactly that: a grant that could not be made
     * is said, because a person who believes they are visible and is not may wait for help that is looking elsewhere.
     */
    fun helpLocation(outcome: com.cirava.app.data.location.cloud.EmergencyLocationShare.Outcome): UiText = when {
        outcome.shared == 0 && outcome.failed == 0 -> res(R.string.safety_copy_help_location_nobody)
        outcome.shared == 0 -> res(R.string.safety_copy_help_location_failed)
        outcome.failed == 0 -> res(R.string.safety_copy_help_location_shared)
        else -> UiText.Plural(R.plurals.safety_copy_help_location_partly, outcome.failed, outcome.failed)
    }

    val EMERGENCY_LINE: UiText = res(R.string.safety_copy_emergency_line)

    /** The help dialog when the last circle that could be asked has gone while it was open. */
    val NO_AUDIENCE_FOR_HELP: UiText = res(R.string.safety_copy_no_audience_for_help)

    /** The help dialog when the circle the person chose has gone while it was open. */
    val CHOSEN_CIRCLE_GONE: UiText = res(R.string.safety_copy_chosen_circle_gone)

    /** The person's own short time (7:05 PM or 19:05), in their locale and zone at the moment of rendering. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        com.cirava.app.core.design.component.PhoneClock.shortTime().withLocale(locale).format(instant.atZone(zone))

    fun duration(d: Duration): UiText {
        val minutes = d.toMinutes()
        return when {
            minutes < 60 -> plural(R.plurals.safety_copy_duration_minutes, minutes.toInt(), minutes)
            minutes % 60 == 0L -> plural(R.plurals.safety_copy_duration_hours, (minutes / 60).toInt(), minutes / 60)
            else -> res(R.string.safety_copy_duration_hours_minutes, minutes / 60, minutes % 60)
        }
    }

    /** "Ends in 42 min", or the honest past tense once it has passed. */
    fun remaining(session: SafetySession, now: Instant): UiText {
        val left = session.remainingAt(now)
        if (left.isZero) return res(R.string.safety_copy_time_is_up)
        return res(R.string.safety_copy_ends_in, duration(Duration.ofMinutes((left.seconds + 59) / 60)))
    }

    /** [remaining] as the tail of a sentence ("Check-in running · ends in 42 min"). */
    fun remainingInline(session: SafetySession, now: Instant): UiText {
        val left = session.remainingAt(now)
        if (left.isZero) return res(R.string.safety_copy_time_is_up_inline)
        return res(R.string.safety_copy_ends_in_inline, duration(Duration.ofMinutes((left.seconds + 59) / 60)))
    }

    fun kind(kind: SafetySessionKind): UiText = when (kind) {
        SafetySessionKind.CheckIn -> res(R.string.safety_copy_kind_check_in)
        is SafetySessionKind.Journey -> res(R.string.safety_copy_kind_heading_to, kind.destinationLabel)
    }

    fun sessionState(state: SafetySessionState): UiText = when (state) {
        SafetySessionState.Active -> res(R.string.safety_copy_state_running)
        SafetySessionState.Completed -> res(R.string.safety_copy_state_confirmed_okay)
        SafetySessionState.Cancelled -> res(R.string.safety_copy_state_cancelled)
        SafetySessionState.Missed -> res(R.string.safety_copy_state_missed)
    }

    /** [sessionState] inside a sentence, where English writes it in lower case. */
    private fun sessionStateInline(state: SafetySessionState): UiText = when (state) {
        SafetySessionState.Active -> res(R.string.safety_copy_state_running_inline)
        SafetySessionState.Completed -> res(R.string.safety_copy_state_confirmed_okay_inline)
        SafetySessionState.Cancelled -> res(R.string.safety_copy_state_cancelled_inline)
        SafetySessionState.Missed -> res(R.string.safety_copy_state_missed_inline)
    }

    /** Added to a confirmation when the server could not be reached; Cirava keeps trying while the app is open. */
    val NOT_YET_SENT: UiText = res(R.string.safety_copy_not_yet_sent)

    /** A confirmation with [NOT_YET_SENT] after it. */
    fun withNotYetSent(confirmation: UiText): UiText = res(R.string.safety_copy_sentence_then_not_yet_sent, confirmation, NOT_YET_SENT)

    /** A line for an ended session in the recent list. */
    fun sessionSummary(session: SafetySession, circleName: String? = null): UiText {
        // A missed check-in is about its deadline; one the person ended is about when they ended it,
        // not when it would have run out.
        val at = if (session.state == SafetySessionState.Missed) session.expectedUntil else session.endedAt ?: session.expectedUntil
        return if (circleName == null) res(R.string.safety_copy_session_summary, kind(session.kind), sessionState(session.state), time(at))
        else res(R.string.safety_copy_session_summary_in_circle, kind(session.kind), circleName, sessionState(session.state), time(at))
    }

    /**
     * Inside the app, where only its owner is looking, who it is comes first: "Someone in Family asked for
     * help" left a family of five to work out which one. Notifications stay nameless.
     */
    private fun subjectName(row: AlertRow): String? = PersonNames.of(row.alert.subject).takeUnless { PersonNames.isUnnamed(it) }

    fun alertTitle(row: AlertRow): UiText = subjectName(row).takeUnless { row.isMine }?.let { name ->
        when (row.alert.cause) {
            is SafetyAlertCause.MissedCheckIn -> res(R.string.safety_copy_title_person_missed, name, row.circleName)
            SafetyAlertCause.HelpRequested -> res(R.string.safety_copy_title_person_asked_help, name, row.circleName)
            is SafetyAlertCause.RouteDeviation -> res(R.string.safety_copy_title_person_off_route, name, row.circleName)
        }
    } ?: when (row.alert.cause) {
        is SafetyAlertCause.MissedCheckIn ->
            if (row.isMine) res(R.string.safety_copy_title_you_missed) else res(R.string.safety_copy_title_someone_missed, row.circleName)
        SafetyAlertCause.HelpRequested ->
            if (row.isMine) res(R.string.safety_copy_title_you_asked_help, row.circleName) else res(R.string.safety_copy_title_someone_asked_help, row.circleName)
        is SafetyAlertCause.RouteDeviation ->
            if (row.isMine) res(R.string.safety_copy_title_you_off_route) else res(R.string.safety_copy_title_someone_off_route, row.circleName)
    }

    fun alertState(alert: SafetyAlert): UiText = when (alert.state) {
        SafetyAlertState.Open -> res(R.string.safety_copy_alert_open)
        SafetyAlertState.Acknowledged -> plural(R.plurals.safety_copy_alert_acknowledged_by, alert.acknowledgements.size, alert.acknowledgements.size)
        SafetyAlertState.Resolved -> when (alert.resolution) {
            SafetyAlertResolution.ConfirmedOkay -> res(R.string.safety_copy_alert_resolved_okay_at, time(alert.resolvedAt!!))
            SafetyAlertResolution.Withdrawn -> res(R.string.safety_copy_alert_withdrawn_at, time(alert.resolvedAt!!))
            null -> res(R.string.safety_copy_alert_resolved)
        }
    }

    /** The honest delivery line: who would be told, and that nobody has been. */
    fun delivery(alert: SafetyAlert): UiText {
        val awaiting = alert.deliveries.values.count { it == DeliveryStatus.AwaitingRemoteCapability }
        val acknowledged = alert.deliveries.values.count { it == DeliveryStatus.Acknowledged }
        val total = alert.deliveries.size
        if (total == 0) return res(R.string.safety_copy_delivery_nobody)
        val parts = mutableListOf(plural(R.plurals.safety_copy_delivery_people_in_circle, total, total))
        if (acknowledged > 0) parts += plural(R.plurals.safety_copy_delivery_acknowledged_here, acknowledged, acknowledged)
        if (awaiting > 0) parts += plural(R.plurals.safety_copy_delivery_not_reachable, awaiting, awaiting)
        return UiText.Join(parts, R.string.list_separator_dot)
    }

    /** When the miss was found long after it was due, say so rather than pretending it was instant. */
    fun missedGap(session: SafetySession): UiText? {
        val observed = session.missedObservedAt ?: return null
        val gap = Duration.between(session.expectedUntil, observed)
        return if (gap < Duration.ofMinutes(2)) null
        else res(R.string.safety_copy_missed_gap, time(session.expectedUntil), time(observed), duration(Duration.ofMinutes(gap.toMinutes())))
    }

    fun error(error: SafetyError): UiText = when (error) {
        SafetyError.SessionNotFound -> res(R.string.safety_copy_error_session_not_found)
        SafetyError.AlertNotFound -> res(R.string.safety_copy_error_alert_not_found)
        SafetyError.CircleNotFound -> res(R.string.safety_copy_error_circle_not_found)
        is SafetyError.Denied -> res(R.string.safety_copy_error_denied, CircleCopy.denial(error.reason))
        is SafetyError.InvalidSessionTransition -> res(R.string.safety_copy_error_session_already_ended, sessionStateInline(error.from))
        is SafetyError.InvalidAlertTransition -> res(R.string.safety_copy_error_alert_already_resolved)
        is SafetyError.InvalidInput -> error.message.raw()
        SafetyError.SessionAlreadyActive -> res(R.string.safety_copy_error_session_already_active)
        SafetyError.StorageUnavailable -> res(R.string.safety_copy_error_storage_unavailable)
    }
}
