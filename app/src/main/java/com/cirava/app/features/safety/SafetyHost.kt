package com.cirava.app.features.safety

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyPreferences
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetyStoreStatus
import kotlinx.coroutines.flow.StateFlow
import java.time.Duration
import java.time.Instant

/** A circle the person may ask to check on them, and how many others would be waited on. */
data class AudienceOption(val circle: Circle, val otherMembers: Int)

data class AlertRow(
    val alert: SafetyAlert,
    /** The circle's own name, or the words for "a circle" when it has gone. */
    val circleName: UiText,
    /** The alert is about the signed-in person. */
    val isMine: Boolean,
    val acknowledgedByMe: Boolean
)

sealed interface SafetyOverviewState {
    data object NoSession : SafetyOverviewState
    data object Loading : SafetyOverviewState

    /** The store cannot be trusted; nothing is shown from it and nothing can be started until it is reset. */
    data class Unavailable(val status: SafetyStoreStatus) : SafetyOverviewState

    data class Content(
        val activeSession: SafetySession?,
        val activeCircleName: UiText?,
        val myOpenAlerts: List<AlertRow>,
        val audienceOpenAlerts: List<AlertRow>,
        /** Ended sessions and resolved alerts still within retention, newest first. */
        val recentSessions: List<SafetySession>,
        val recentAlerts: List<AlertRow>,
        val audiences: List<AudienceOption>,
        val now: Instant
    ) : SafetyOverviewState {
        val hasSomethingOpen: Boolean get() = activeSession != null || myOpenAlerts.isNotEmpty() || audienceOpenAlerts.isNotEmpty()
    }
}

sealed interface SafetyAlertDetailState {
    data object Loading : SafetyAlertDetailState

    /** Does not exist, or may no longer be seen by this person. Nothing from it is shown. */
    data object Unavailable : SafetyAlertDetailState

    data class Content(val row: AlertRow, val session: SafetySession?, val now: Instant) : SafetyAlertDetailState
}

data class SafetySettingsState(
    val preferences: SafetyPreferences,
    val audiences: List<AudienceOption>,
    /** The person's saved places, any of which can end a check-in on arrival (Phase 18). */
    val places: List<ArrivalPlace> = emptyList()
)

/**
 * A saved place offered as "end this when I get there". The name is for the person choosing; only
 * the id leaves the phone, and the coordinate never does (the device evaluates its own geofence).
 */
data class ArrivalPlace(val id: PlaceId, val name: String)

sealed interface SafetyMessage {
    data class Success(val text: UiText) : SafetyMessage
    data class Failure(val text: UiText) : SafetyMessage
}

/**
 * What the safety screens need from whoever drives them. `SafetyViewModel` is the
 * production implementation; the navigation host depends only on this.
 */
interface SafetyHost {
    val overview: StateFlow<SafetyOverviewState>
    val alertDetail: StateFlow<SafetyAlertDetailState>
    val settings: StateFlow<SafetySettingsState>
    val message: StateFlow<SafetyMessage?>

    /**
     * Whether Cirava can actually carry an alert to somebody else's phone (docs/adr/0045).
     *
     * Here because the screens said "Cirava can't yet deliver them to anyone else's phone" as a
     * constant, which was exactly true until Phase 16 bound a gateway and became a lie afterwards. A
     * safety screen that understates what happened is as dishonest as one that overstates it:
     * somebody told nobody had been reached might not call the person they should have.
     */
    val remoteDeliveryAvailable: Boolean

    fun now(): Instant

    /** A safety screen became / stopped being visible: the remaining-time ticker runs only while one is. */
    fun screenStarted()
    fun screenStopped()

    /** [arriveAt]: a saved place whose geofence entry ends the check-in by itself. */
    fun start(audience: CircleId, kind: SafetySessionKind, note: String?, duration: Duration, arriveAt: PlaceId? = null)

    /** "I'm okay" on a running check-in: completes exactly that session. */
    fun completeSession(id: SafetySessionId)
    fun cancelSession(id: SafetySessionId)
    /**
     * Asks [audience] for help. [shareLocation]: also let that circle see where the person is for the next hour,
     * through an ordinary time-limited grant the person chose on the dialog (5 Dec 2026).
     */
    fun requestHelp(audience: CircleId, shareLocation: Boolean = false)

    /** Whether the help dialog can offer "let them see where I am" on this build. */
    val canShareLocationOnHelp: Boolean get() = false

    /** One tap: "I'm at Home" (or "I'm here and okay") into [audience]'s chat (5 Dec 2026). */
    fun sayImHere(audience: CircleId) {}

    /** Whether this build can post the "I'm here" message. */
    val canSayImHere: Boolean get() = false

    fun selectAlert(id: SafetyAlertId)
    fun acknowledge(id: SafetyAlertId)

    /** "I'm okay" / "Withdraw" on an alert: resolves exactly that alert, never "the oldest one". */
    fun resolve(id: SafetyAlertId, resolution: SafetyAlertResolution)

    fun setDefaultAudience(id: CircleId?)
    fun setDefaultDuration(duration: Duration)

    fun resetStore()
    fun clearMessage()
}
