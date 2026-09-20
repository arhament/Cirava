package com.cirava.app

import android.app.Application
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.push.PushGateway
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.safety.service.SafetyService
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CiravaApplication : Application() {

    @Inject lateinit var notifications: NotificationService
    @Inject lateinit var safety: SafetyService
    @Inject lateinit var driving: DrivingService
    @Inject lateinit var messaging: MessagingService
    @Inject lateinit var circleSync: CircleSync
    @Inject lateinit var push: PushGateway
    @Inject lateinit var locationCloud: com.cirava.app.data.location.cloud.LocationCloudService

    override fun onCreate() {
        super.onCreate()
        // Event-driven only: both subscribe to local streams (events, foreground); nothing polls, nothing schedules.
        notifications.start()
        safety.start()
        driving.start()
        messaging.start()
        // Pull the server's circles when a session exists and the app is in front; wipe them when it ends (docs/adr/0034).
        circleSync.start()
        // Register this phone's push address for the session so the server can wake it; honest state otherwise (docs/adr/0036).
        push.start()
        // The location cloud: publishes only when the person's switch and the server's grants say so; views while in front (docs/adr/0038).
        locationCloud.start()
    }
}
