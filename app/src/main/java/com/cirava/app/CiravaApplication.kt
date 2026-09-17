package com.cirava.app

import android.app.Application
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.safety.service.SafetyService
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CiravaApplication : Application() {

    @Inject lateinit var notifications: NotificationService
    @Inject lateinit var safety: SafetyService
    @Inject lateinit var driving: DrivingService

    override fun onCreate() {
        super.onCreate()
        // Event-driven only: both subscribe to local streams (events, foreground); nothing polls, nothing schedules.
        notifications.start()
        safety.start()
        driving.start()
    }
}
