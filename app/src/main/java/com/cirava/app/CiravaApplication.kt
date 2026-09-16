package com.cirava.app

import android.app.Application
import com.cirava.app.domain.notification.NotificationService
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CiravaApplication : Application() {

    @Inject lateinit var notifications: NotificationService

    override fun onCreate() {
        super.onCreate()
        // Event-driven only: subscribes to the local event stream; polls nothing, schedules nothing.
        notifications.start()
    }
}
