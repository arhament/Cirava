package com.cirava.app

import com.cirava.app.R
import android.app.Application
import com.cirava.app.data.circle.CircleSync
import com.cirava.app.data.push.PushGateway
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.driving.service.DrivingService
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.safety.service.SafetyService
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class CiravaApplication : Application() {

    @Inject lateinit var notifications: NotificationService
    @Inject lateinit var safety: SafetyService
    @Inject lateinit var driving: DrivingService
    @Inject lateinit var messaging: MessagingService
    @Inject lateinit var circleSync: CircleSync
    @Inject lateinit var push: PushGateway
    @Inject lateinit var pushHandlers: com.cirava.app.data.push.PushHandlers
    @Inject lateinit var locationCloud: com.cirava.app.data.location.cloud.LocationCloudService
    @Inject lateinit var engine: com.cirava.app.data.location.DeviceLocationRepository
    @Inject lateinit var geofences: com.cirava.app.data.automation.PlaceGeofenceWatcher
    @Inject lateinit var deviceFacts: com.cirava.app.data.automation.DeviceFactPublisher
    @Inject lateinit var appScope: kotlinx.coroutines.CoroutineScope
    @Inject lateinit var safetySync: com.cirava.app.data.safety.SafetySync
    @Inject lateinit var contactAlerts: com.cirava.app.data.safety.ContactAlertSync
    @Inject lateinit var plannerNotifications: com.cirava.app.data.planner.PlannerNotificationSync
    @Inject lateinit var automationNotifications: com.cirava.app.data.automation.AutomationNotificationSync
    @Inject lateinit var calls: com.cirava.app.domain.calls.CallController
    @Inject lateinit var callPresence: com.cirava.app.data.calls.CallPresence

    override fun onCreate() {
        super.onCreate()
        nameUnnamedPeople()
        // Event-driven only: both subscribe to local streams (events, foreground); nothing polls, nothing schedules.
        notifications.start()
        safety.start()
        driving.start()
        messaging.start()
        // Pull the server's circles when a session exists and the app is in front; wipe them when it ends (docs/adr/0034).
        circleSync.start()
        // Register this phone's push address for the session so the server can wake it; honest state otherwise (docs/adr/0036).
        push.start()
        // Registered here, synchronously, so a wake-up that started this process finds them.
        pushHandlers.start()
        // The location cloud: publishes only when the person's switch and the server's grants say so; views while in front (docs/adr/0038).
        locationCloud.start()
        // The server's safety state, on foreground and on every safety wake-up. Before the recovery
        // audit nothing called `SafetySyncGateway.state` at all: an audience member's phone never
        // showed anybody else's alert, and the subject never learned what the server had decided.
        safetySync.start()
        // Alerts that reach this person as somebody's emergency contact (R9); they are not in that circle.
        contactAlerts.start()
        // Gatherings, reminders and announcements: on push, on foreground and on the realtime socket (docs/adr/0044).
        plannerNotifications.start()
        automationNotifications.start()
        // Calls (docs/adr/0050): listen for "call X" on the socket and push; keep Android told while one exists.
        calls.start()
        callPresence.start()

        // This phone's own observations, carried to the server so the five device-observed triggers
        // can fire (docs/adr/0046, gap C). Wired here, in the open, because the defect this repairs
        // was precisely a producer nobody consumed: `locationCloud.transitions` has existed since
        // Phase 17 and had no subscriber in `src/main` at all. The geofence watcher is given the
        // engine's own state flow rather than opening a collector of its own -- one location system.
        appScope.launch { geofences.follow(engine.state) }
        deviceFacts.start(locationCloud.transitions, geofences.transitions)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        nameUnnamedPeople()
    }

    /** "Member 32c08f" in the reader's language; see [com.cirava.app.domain.identity.PersonNames.unnamedPrefix]. */
    private fun nameUnnamedPeople() {
        com.cirava.app.domain.identity.PersonNames.unnamedPrefix = getString(R.string.person_unnamed_prefix)
    }
}
