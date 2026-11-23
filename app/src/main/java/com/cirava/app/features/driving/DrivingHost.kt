package com.cirava.app.features.driving

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.circle.Circle
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.driving.DrivingAssessment
import com.cirava.app.domain.driving.DrivingPreferences
import com.cirava.app.domain.driving.DrivingSession
import com.cirava.app.domain.driving.DrivingSessionId
import com.cirava.app.domain.driving.DrivingShareGrant
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.safety.SafetySession
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

sealed interface DrivingOverviewState {
    data object NoSession : DrivingOverviewState
    data object Loading : DrivingOverviewState

    /** The store cannot be trusted; nothing is shown from it until it is reset. */
    data class Unavailable(val status: DrivingStoreStatus) : DrivingOverviewState

    data class Content(
        val active: DrivingSession?,
        /** What Cirava can see right now. The location truth it rests on is read from the `LocationHost` by the screen. */
        val assessment: DrivingAssessment,
        /** The active check-in, read-only: driving never touches it. */
        val safety: SafetySession?,
        val recent: List<DrivingSession>,
        val share: DrivingShareGrant?,
        val shareCircleName: String?,
        val preferences: DrivingPreferences,
        val now: Instant,
        /** Whether other phones can be told at all on this build (a backend is bound). */
        val reachesOtherPhones: Boolean = false
    ) : DrivingOverviewState
}

data class DrivingSettingsState(
    val preferences: DrivingPreferences,
    val share: DrivingShareGrant?,
    /** Circles the person is an active member of: the only possible audiences. */
    val circles: List<Circle>,
    /** The server hears this phone's driving state, so the chosen circle's phones can show it. */
    val reachesOtherPhones: Boolean = false
)

sealed interface DrivingMessage {
    data class Success(val text: UiText) : DrivingMessage
    data class Failure(val text: UiText) : DrivingMessage
}

/**
 * What the driving screens need from whoever drives them. `DrivingViewModel` is the
 * production implementation; the navigation host depends only on this.
 */
interface DrivingHost {
    val overview: StateFlow<DrivingOverviewState>
    val settings: StateFlow<DrivingSettingsState>
    val message: StateFlow<DrivingMessage?>

    fun now(): Instant

    /** The driving screen became / stopped being visible: evidence and the elapsed-time ticker run only while it is. */
    fun screenStarted()
    fun screenStopped()

    fun startDriving()
    fun endDriving(id: DrivingSessionId)

    fun shareWith(circleId: CircleId?)
    fun setDistractionAwareness(enabled: Boolean)

    fun resetStore()
    fun clearMessage()
}
