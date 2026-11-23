package com.cirava.app.features.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.domain.notification.InAppMessage
import com.cirava.app.domain.notification.NotificationDelivery
import com.cirava.app.domain.notification.NotificationPermissionStatus
import com.cirava.app.domain.notification.NotificationPreferencesStore
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.NotificationTargetResolver
import com.cirava.app.domain.notification.TargetResolution
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.LocalTime
import javax.inject.Inject

@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val store: NotificationPreferencesStore,
    private val delivery: NotificationDelivery,
    private val service: NotificationService,
    private val resolver: NotificationTargetResolver
) : ViewModel(), NotificationsHost {

    private val permission = MutableStateFlow(delivery.permission())
    private val permanentlyDenied = MutableStateFlow(false)

    override val settings: StateFlow<NotificationSettingsState> =
        combine(store.preferences, permission, permanentlyDenied) { p, perm, permanent -> NotificationSettingsState(p, perm, permanent) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NotificationSettingsState(store.preferences.value, permission.value, false))

    // Re-shared from the ViewModel scope so composition receives updates on the main thread,
    // not inline on whichever thread the service wrote from.
    override val inApp: StateFlow<List<InAppMessage>> =
        service.inApp.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), service.inApp.value)

    override fun setCircleEnabled(enabled: Boolean) = store.update { it.copy(circleEnabled = enabled) }
    override fun setLocationEnabled(enabled: Boolean) = store.update { it.copy(locationEnabled = enabled) }
    override fun setSafetyEnabled(enabled: Boolean) = store.update { it.copy(safetyEnabled = enabled) }
    override fun setDrivingEnabled(enabled: Boolean) = store.update { it.copy(drivingEnabled = enabled) }
    override fun setMessagingEnabled(enabled: Boolean) = store.update { it.copy(messagingEnabled = enabled) }
    override fun setPlannerEnabled(enabled: Boolean) = store.update { it.copy(plannerEnabled = enabled) }
    override fun setQuietEnabled(enabled: Boolean) = store.update { it.copy(quiet = it.quiet.copy(enabled = enabled)) }
    override fun setQuietWindow(start: LocalTime, end: LocalTime) {
        if (start == end) return
        store.update { it.copy(quiet = it.quiet.copy(start = start, end = end)) }
    }

    override fun onPermissionResult(granted: Boolean, canAskAgain: Boolean) {
        permanentlyDenied.value = !granted && !canAskAgain
        permission.value = delivery.permission()
        if (granted) delivery.ensureChannels()
    }

    override fun resumed() {
        permission.value = delivery.permission()
        if (permission.value == NotificationPermissionStatus.Granted) permanentlyDenied.value = false
    }

    override fun dismissInApp(id: String) = service.dismissInApp(id)

    override suspend fun resolve(target: NotificationTarget): TargetResolution = resolver.resolve(target)
}
