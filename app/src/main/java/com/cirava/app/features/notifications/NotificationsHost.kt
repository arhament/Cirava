package com.cirava.app.features.notifications

import com.cirava.app.domain.notification.InAppMessage
import com.cirava.app.domain.notification.NotificationPermissionStatus
import com.cirava.app.domain.notification.NotificationPreferences
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.TargetResolution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import javax.inject.Inject
import javax.inject.Singleton

/** A tapped target waiting for the navigation host to re-authorize and route it. */
@Singleton
class PendingTargetStore @Inject constructor() {
    private val mutable = MutableStateFlow<NotificationTarget?>(null)
    val pending: StateFlow<NotificationTarget?> = mutable.asStateFlow()
    fun offer(target: NotificationTarget?) { mutable.value = target }
    fun consume() { mutable.value = null }
}

data class NotificationSettingsState(
    val preferences: NotificationPreferences,
    val permission: NotificationPermissionStatus,
    /** After a denial with no rationale available, Android will not ask again; only settings can change it. */
    val permissionPermanentlyDenied: Boolean
)

/**
 * What the notification surfaces need from whoever drives them. `NotificationsViewModel`
 * is the production implementation; the navigation host depends only on this.
 */
interface NotificationsHost {
    val settings: StateFlow<NotificationSettingsState>
    val inApp: StateFlow<List<InAppMessage>>

    fun setCircleEnabled(enabled: Boolean)
    fun setLocationEnabled(enabled: Boolean)
    fun setSafetyEnabled(enabled: Boolean)
    fun setDrivingEnabled(enabled: Boolean)
    fun setMessagingEnabled(enabled: Boolean)
    fun setPlannerEnabled(enabled: Boolean)
    fun setQuietEnabled(enabled: Boolean)
    fun setQuietWindow(start: LocalTime, end: LocalTime)

    /** The platform dialog result, reported by the screen that launched it. */
    fun onPermissionResult(granted: Boolean, canAskAgain: Boolean)
    fun resumed()

    fun dismissInApp(id: String)

    /** Re-authorizes a tapped target now. */
    suspend fun resolve(target: NotificationTarget): TargetResolution
}
