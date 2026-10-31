package com.cirava.app.features.driving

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

    const val OBSERVATION_LIMIT =
        "Cirava only sees anything while it is open on this screen. It doesn't run in the background, and it doesn't use the phone's motion sensors."

    const val INTERACTION_CAVEAT = "Observed while Cirava was running. Cirava can't see everything the phone is used for."

    const val REMOTE_LIMITATION = "Nobody else's phone is told. Cirava can't deliver anything to other phones yet."

    /** The server could not be reached when driving mode changed; it is offered again when this screen opens. */
    const val NOT_YET_TOLD = "Cirava couldn't be reached, so your circle hasn't been told yet. It's sent again when you open Driving."


    /** What crosses when driving mode is shared, said where it is shared. */
    fun sharedLine(circleName: String?) =
        "Only whether you're in driving mode reaches ${circleName ?: "the circle you chose"} — never where you are, how fast, or for how long."

    const val PRIVATE_LINE ="Driving mode is private. In Settings you can let one circle see when you're driving."

    const val NOT_NAVIGATION = "Driving mode is not navigation, not a speed limit, and not a score."

    /** The person's own short time (7:05 PM or 19:05), in their locale and zone at the moment of rendering. */
    fun time(instant: Instant, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String =
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant.atZone(zone))

    fun duration(d: Duration): String {
        val minutes = d.toMinutes()
        return when {
            minutes < 1 -> "under a minute"
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }

    /** The headline of the read-out: certainty in the words, never a number dressed as one. */
    fun confidence(c: DrivingConfidence): String = when (c) {
        DrivingConfidence.UserStarted -> "Driving mode is on because you started it"
        DrivingConfidence.LikelyDriving -> "The phone looks like it's in a moving vehicle"
        DrivingConfidence.PossibleDriving -> "The phone may be moving"
        DrivingConfidence.NotDriving -> "The phone doesn't seem to be moving"
        DrivingConfidence.Unknown -> "Cirava can't tell whether the phone is moving"
    }

    fun reason(r: EvidenceReason): String = when (r) {
        EvidenceReason.UserStartedSession -> "You started driving mode."
        EvidenceReason.NoEvidence -> "No location has been received on this screen yet."
        EvidenceReason.StaleEvidence -> "The last location is too old to say anything about now."
        EvidenceReason.MockedLocation -> "The location is marked as mocked, so it isn't used."
        EvidenceReason.NoSpeedInSample -> "The last location came without a speed."
        EvidenceReason.ApproximateLocation -> "Location is approximate, so movement is only a rough read."
        EvidenceReason.Stationary -> "The last speed reading was about zero."
        EvidenceReason.LowMovement -> "The last speed reading was walking pace."
        EvidenceReason.SustainedMovement -> "The last speed reading was faster than walking."
        EvidenceReason.ElevatedTooBrief -> "The speed reading is high, but not yet for a full minute."
        EvidenceReason.ElevatedSustained -> "The speed has stayed high for over a minute."
    }

    fun movement(level: MovementLevel): String = when (level) {
        MovementLevel.Stationary -> "stationary"
        MovementLevel.Low -> "walking pace"
        MovementLevel.Sustained -> "faster than walking"
        MovementLevel.Elevated -> "vehicle-like speed"
    }

    fun elevatedFor(a: DrivingAssessment): String? =
        if (a.elevatedFor > Duration.ZERO) "High speed observed for ${duration(a.elevatedFor)}" else null

    fun sessionState(state: DrivingSessionState): String = when (state) {
        DrivingSessionState.Active -> "Driving mode on"
        DrivingSessionState.Completed -> "Ended"
        DrivingSessionState.Abandoned -> "Ended without you (nothing observed for a long time)"
    }

    /** A line for a past session: when, how long, and the honest summary of what was seen. */
    fun sessionSummary(s: DrivingSession, now: Instant): String {
        val seen = when {
            s.evidence.usableSampleCount == 0 -> "no usable location"
            else -> s.evidence.peakMovement?.let { "up to ${movement(it)}" } ?: "no movement seen"
        }
        val interactions = if (s.interactions.total == 0) "no interactions observed" else "${s.interactions.total} ${if (s.interactions.total == 1) "interaction" else "interactions"} observed"
        return "${time(s.startedAt)} · ${duration(s.elapsedAt(now))} · $seen · $interactions · ${sessionState(s.state)}"
    }

    fun interactions(s: DrivingSession): String = when (s.interactions.total) {
        0 -> "No phone interaction observed so far."
        1 -> "1 interaction observed: ${interactionDetail(s)}."
        else -> "${s.interactions.total} interactions observed: ${interactionDetail(s)}."
    }

    private fun interactionDetail(s: DrivingSession): String = listOfNotNull(
        s.interactions.appOpened.takeIf { it > 0 }?.let { "Cirava opened $it×" },
        s.interactions.screenOn.takeIf { it > 0 }?.let { "screen turned on $it×" }
    ).joinToString(", ")

    fun error(error: DrivingError): String = when (error) {
        DrivingError.SessionNotFound -> "That driving session no longer exists."
        DrivingError.SessionAlreadyActive -> "Driving mode is already on."
        DrivingError.GrantNotFound -> "That sharing no longer exists."
        is DrivingError.Denied -> "You can't do that: ${CircleCopy.denial(error.reason)}."
        is DrivingError.InvalidTransition -> "That session already ended."
        DrivingError.StorageUnavailable -> "Driving records can't be saved on this phone right now."
    }
}
