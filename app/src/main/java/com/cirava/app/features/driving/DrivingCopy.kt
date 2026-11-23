package com.cirava.app.features.driving

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.plural
import com.cirava.app.domain.driving.DrivingAssessment
import com.cirava.app.domain.driving.DrivingConfidence
import com.cirava.app.domain.driving.DrivingError
import com.cirava.app.domain.driving.DrivingSession
import com.cirava.app.domain.driving.DrivingSessionState
import com.cirava.app.domain.driving.EvidenceReason
import com.cirava.app.domain.driving.MovementLevel
import com.cirava.app.features.circles.CircleCopy
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Every sentence the driving screens say. The rule is the product rule: say what
 * Cirava observed, say what it inferred, and say what it could not know — in that
 * order, without adjectives (docs/adr/0023).
 */
object DrivingCopy {

    val OBSERVATION_LIMIT: UiText = res(R.string.driving_copy_observation_limit)

    val INTERACTION_CAVEAT: UiText = res(R.string.driving_copy_interaction_caveat)

    val REMOTE_LIMITATION: UiText = res(R.string.driving_copy_remote_limitation)

    /** The server could not be reached when driving mode changed; it is offered again when this screen opens. */
    val NOT_YET_TOLD: UiText = res(R.string.driving_copy_not_yet_told)


    /** What crosses when driving mode is shared, said where it is shared. */
    fun sharedLine(circleName: String?): UiText =
        res(R.string.driving_copy_shared_line, circleName ?: res(R.string.driving_copy_the_circle_you_chose))

    val PRIVATE_LINE: UiText = res(R.string.driving_copy_private_line)

    val NOT_NAVIGATION: UiText = res(R.string.driving_copy_not_navigation)

    /** The person's own short time (7:05 PM or 19:05), in their locale and zone at the moment of rendering. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        com.cirava.app.core.design.component.PhoneClock.shortTime().withLocale(locale).format(instant.atZone(zone))

    fun duration(d: Duration): UiText {
        val minutes = d.toMinutes()
        return when {
            minutes < 1 -> res(R.string.driving_copy_duration_under_a_minute)
            minutes < 60 -> plural(R.plurals.driving_copy_duration_minutes, minutes.toInt(), minutes)
            minutes % 60 == 0L -> plural(R.plurals.driving_copy_duration_hours, (minutes / 60).toInt(), minutes / 60)
            else -> res(R.string.driving_copy_duration_hours_minutes, minutes / 60, minutes % 60)
        }
    }

    /** The headline of the read-out: certainty in the words, never a number dressed as one. */
    fun confidence(c: DrivingConfidence): UiText = when (c) {
        DrivingConfidence.UserStarted -> res(R.string.driving_copy_confidence_user_started)
        DrivingConfidence.LikelyDriving -> res(R.string.driving_copy_confidence_likely)
        DrivingConfidence.PossibleDriving -> res(R.string.driving_copy_confidence_possible)
        DrivingConfidence.NotDriving -> res(R.string.driving_copy_confidence_not_driving)
        DrivingConfidence.Unknown -> res(R.string.driving_copy_confidence_unknown)
    }

    fun reason(r: EvidenceReason): UiText = when (r) {
        EvidenceReason.UserStartedSession -> res(R.string.driving_copy_reason_user_started)
        EvidenceReason.NoEvidence -> res(R.string.driving_copy_reason_no_evidence)
        EvidenceReason.StaleEvidence -> res(R.string.driving_copy_reason_stale)
        EvidenceReason.MockedLocation -> res(R.string.driving_copy_reason_mocked)
        EvidenceReason.NoSpeedInSample -> res(R.string.driving_copy_reason_no_speed)
        EvidenceReason.ApproximateLocation -> res(R.string.driving_copy_reason_approximate)
        EvidenceReason.Stationary -> res(R.string.driving_copy_reason_stationary)
        EvidenceReason.LowMovement -> res(R.string.driving_copy_reason_low_movement)
        EvidenceReason.SustainedMovement -> res(R.string.driving_copy_reason_sustained)
        EvidenceReason.ElevatedTooBrief -> res(R.string.driving_copy_reason_elevated_brief)
        EvidenceReason.ElevatedSustained -> res(R.string.driving_copy_reason_elevated_sustained)
    }

    fun movement(level: MovementLevel): UiText = when (level) {
        MovementLevel.Stationary -> res(R.string.driving_copy_movement_stationary)
        MovementLevel.Low -> res(R.string.driving_copy_movement_low)
        MovementLevel.Sustained -> res(R.string.driving_copy_movement_sustained)
        MovementLevel.Elevated -> res(R.string.driving_copy_movement_elevated)
    }

    fun elevatedFor(a: DrivingAssessment): UiText? =
        if (a.elevatedFor > Duration.ZERO) res(R.string.driving_copy_elevated_for, duration(a.elevatedFor)) else null

    fun sessionState(state: DrivingSessionState): UiText = when (state) {
        DrivingSessionState.Active -> res(R.string.driving_copy_state_active)
        DrivingSessionState.Completed -> res(R.string.driving_copy_state_completed)
        DrivingSessionState.Abandoned -> res(R.string.driving_copy_state_abandoned)
    }

    /** A line for a past session: when, how long, and the honest summary of what was seen. */
    fun sessionSummary(s: DrivingSession, now: Instant): UiText {
        val seen = when {
            s.evidence.usableSampleCount == 0 -> res(R.string.driving_copy_seen_no_usable_location)
            else -> s.evidence.peakMovement?.let { res(R.string.driving_copy_seen_up_to, movement(it)) } ?: res(R.string.driving_copy_seen_no_movement)
        }
        val interactions = if (s.interactions.total == 0) res(R.string.driving_copy_no_interactions_observed)
            else plural(R.plurals.driving_copy_interactions_observed, s.interactions.total, s.interactions.total)
        return res(R.string.driving_copy_session_summary, time(s.startedAt), duration(s.elapsedAt(now)), seen, interactions, sessionState(s.state))
    }

    fun interactions(s: DrivingSession): UiText = when (s.interactions.total) {
        0 -> res(R.string.driving_copy_interactions_none)
        else -> plural(R.plurals.driving_copy_interactions_detail, s.interactions.total, s.interactions.total, interactionDetail(s))
    }

    private fun interactionDetail(s: DrivingSession): UiText = UiText.Join(
        listOfNotNull(
            s.interactions.appOpened.takeIf { it > 0 }?.let { res(R.string.driving_copy_interaction_app_opened, it) },
            s.interactions.screenOn.takeIf { it > 0 }?.let { res(R.string.driving_copy_interaction_screen_on, it) }
        ),
        R.string.list_separator_comma
    )

    fun error(error: DrivingError): UiText = when (error) {
        DrivingError.SessionNotFound -> res(R.string.driving_copy_error_session_not_found)
        DrivingError.SessionAlreadyActive -> res(R.string.driving_copy_error_already_active)
        DrivingError.GrantNotFound -> res(R.string.driving_copy_error_grant_not_found)
        is DrivingError.Denied -> res(R.string.driving_copy_error_denied, CircleCopy.denial(error.reason))
        is DrivingError.InvalidTransition -> res(R.string.driving_copy_error_invalid_transition)
        DrivingError.StorageUnavailable -> res(R.string.driving_copy_error_storage_unavailable)
    }
}
