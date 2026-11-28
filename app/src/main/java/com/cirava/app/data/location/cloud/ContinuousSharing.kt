package com.cirava.app.data.location.cloud

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.cirava.app.MainActivity
import com.cirava.app.R
import com.cirava.app.domain.notification.AppForegroundState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Continuous sharing (docs/adr/0040, revised by docs/adr/0054): the one way collection outlives the screen. A
 * location foreground service with a persistent notification that names what is happening and carries Stop.
 *
 * Started from the visible app after the person opted in, or — only when Android allows it, that is with
 * "Allow all the time" (`ACCESS_BACKGROUND_LOCATION`) — from the background after a reboot, an update or a kill.
 * Without that permission a background start is not attempted: a quiet notification offers *Tap to resume*, and
 * the tap starts the service (Android's notification exemption). Ends on Stop (a pause the person chose), on
 * sign-out, when the last grant ends. One service, one start: a second start is ignored.
 */
/** The platform call behind the controller, replaceable in tests. */
interface ForegroundServiceLauncher {
    /** True when the service was started; false when the platform refused or nothing may start now. */
    fun start(): Boolean
    fun stop()
}

/** True when Android lets a location service run while Cirava is not in front: "Allow all the time" (always, below Android 10). */
fun hasBackgroundLocation(context: Context): Boolean {
    val foreground = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    if (!foreground) return false
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
}

class AndroidForegroundServiceLauncher(private val context: Context) : ForegroundServiceLauncher {
    override fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return false
        return runCatching { ContextCompat.startForegroundService(context, Intent(context, ContinuousSharingService::class.java)); true }.getOrDefault(false)
    }
    override fun stop() { context.stopService(Intent(context, ContinuousSharingService::class.java)) }
}

@Singleton
class ContinuousSharingController(
    private val launcher: ForegroundServiceLauncher,
    private val foreground: AppForegroundState,
    /** Whether Android lets a location service start and read location while Cirava is not in front. */
    private val backgroundAllowed: () -> Boolean = { false }
) {
    @Inject
    constructor(@ApplicationContext context: Context, foreground: AppForegroundState) : this(AndroidForegroundServiceLauncher(context), foreground, { hasBackgroundLocation(context) })

    private val mutableRunning = MutableStateFlow(false)
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    /** "Allow all the time" is held: a start from the background is worth attempting. */
    fun canStartInBackground(): Boolean = backgroundAllowed()

    /** True when the service runs (or already ran). False when it may not be started from here and now: the caller falls back. */
    @Synchronized
    fun start(): Boolean {
        if (mutableRunning.value) return true
        // Without "Allow all the time" Android refuses a location service started from the background; so does this, before asking.
        if (!foreground.isForeground.value && !backgroundAllowed()) return false
        val started = launcher.start()
        if (started) mutableRunning.value = true
        return started
    }

    /** The service reached the foreground by a route other than [start]: the resume notification, or Android's restart. */
    internal fun serviceStarted() { mutableRunning.value = true }

    fun stop() {
        if (!mutableRunning.value) return
        mutableRunning.value = false
        launcher.stop()
    }

    internal fun serviceStopped() { mutableRunning.value = false }
}

/**
 * The service is a lifetime, not a worker: it holds the foreground state Android
 * requires and shows the notification; collection itself stays in the engine, which
 * [LocationCloudService] drives. `START_STICKY` (docs/adr/0054): killed by Android while the person was sharing, it is
 * restarted, and re-enters the foreground only with "Allow all the time"; without it the person gets *Tap to resume*.
 * A pause the person chose stops it for good: nothing restarts what they stopped.
 */
@AndroidEntryPoint
class ContinuousSharingService : Service() {
    @Inject lateinit var controller: ContinuousSharingController
    @Inject lateinit var cloud: LocationCloudService
    @Inject lateinit var scope: kotlinx.coroutines.CoroutineScope
    @Inject lateinit var resumeNotice: AndroidSharingResumeNotice

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Stop means pause: the decision becomes Paused (kept across restarts), the server withdraws the point.
            scope.launch { cloud.stopSharing() }
            markActive(false)
            controller.stop(); stopSelf(); return START_NOT_STICKY
        }
        if (intent == null) {
            // Android restarted the service after killing the process (START_STICKY). It was running, so the person
            // was sharing; a pause would have stopped it for good. Only with "Allow all the time" may it read location now.
            if (!wasActive()) { stopSelf(); return START_NOT_STICKY }
            if (!controller.canStartInBackground()) { resumeNotice.show(); stopSelf(); return START_NOT_STICKY }
        }
        if (!enterForeground()) {
            // Refused by Android (a background start it does not allow): say so with Tap to resume rather than nothing.
            resumeNotice.show(); controller.serviceStopped(); stopSelf(); return START_NOT_STICKY
        }
        resumeNotice.cancel()
        markActive(true)
        controller.serviceStarted()
        return START_STICKY
    }

    private fun enterForeground(): Boolean = runCatching {
        ensureSharingChannel(this)
        val notification = build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(NOTIFICATION_ID, notification)
    }.isSuccess

    override fun onDestroy() {
        // Stopped by Cirava (pause, sign-out, no grant left): not to be restarted. A kill by Android never reaches here.
        markActive(false)
        controller.serviceStopped()
        super.onDestroy()
    }

    private fun state() = getSharedPreferences(STATE_PREFS, MODE_PRIVATE)
    private fun wasActive() = state().getBoolean(KEY_ACTIVE, false)
    // commit, not apply: Android may kill the process right after; a restart must read what was true.
    private fun markActive(active: Boolean) = state().edit(commit = true) { putBoolean(KEY_ACTIVE, active) }

    private fun build(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ContinuousSharingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setContentTitle(getString(R.string.continuous_sharing_title))
            .setContentText(getString(R.string.continuous_sharing_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, getString(R.string.continuous_sharing_stop), stop)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    companion object {
        const val CHANNEL = "cirava.location.sharing"
        const val NOTIFICATION_ID = 4120
        const val ACTION_STOP = "com.cirava.app.location.STOP_SHARING"
        /** From the resume notification's tap: start again in the foreground (Android's notification exemption). */
        const val ACTION_RESUME = "com.cirava.app.location.RESUME_SHARING"
        private const val STATE_PREFS = "cirava.location.service"
        private const val KEY_ACTIVE = "active"
    }
}

internal fun ensureSharingChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (manager.getNotificationChannel(ContinuousSharingService.CHANNEL) == null) {
        manager.createNotificationChannel(NotificationChannel(ContinuousSharingService.CHANNEL, context.getString(R.string.continuous_sharing_channel), NotificationManager.IMPORTANCE_LOW).apply {
            description = context.getString(R.string.continuous_sharing_channel_description)
            setShowBadge(false)
        })
    }
}

/** What the publishing loop does when sharing is on but cannot restart by itself: offer a tap. Replaceable in tests. */
interface SharingResumeNotice {
    fun show()
    fun cancel()
    object None : SharingResumeNotice { override fun show() {}; override fun cancel() {} }
}

/**
 * One quiet notification: *Location sharing is paused — tap to resume*. The tap starts the service directly
 * (`PendingIntent.getForegroundService`), the route Android allows without "Allow all the time". Shown only while the
 * person's decision is Enabled; never for someone who paused. Nothing is shared until it is tapped.
 */
@Singleton
class AndroidSharingResumeNotice @Inject constructor(@ApplicationContext private val context: Context) : SharingResumeNotice {
    override fun show() {
        if (!androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        ensureSharingChannel(context)
        val resume = Intent(context, ContinuousSharingService::class.java).setAction(ContinuousSharingService.ACTION_RESUME)
        val tap = PendingIntent.getForegroundService(context, 2, resume, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, ContinuousSharingService.CHANNEL)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setContentTitle(context.getString(R.string.continuous_sharing_resume_title))
            .setContentText(context.getString(R.string.continuous_sharing_resume_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.continuous_sharing_resume_text)))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        runCatching { context.getSystemService(NotificationManager::class.java).notify(RESUME_ID, notification) }
    }
    override fun cancel() { runCatching { context.getSystemService(NotificationManager::class.java).cancel(RESUME_ID) } }
    companion object { const val RESUME_ID = 4121 }
}

/**
 * After a reboot or an app update Android has stopped continuous sharing. This wakes Cirava and lets
 * [LocationCloudService.recoverAfterRestart] decide, inside the window Android gives a boot receiver (docs/adr/0054).
 * It starts nothing for a person who did not opt in or who paused.
 */
@AndroidEntryPoint
class SharingRestartReceiver : android.content.BroadcastReceiver() {
    @Inject lateinit var cloud: LocationCloudService
    @Inject lateinit var scope: kotlinx.coroutines.CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        scope.launch {
            try { kotlinx.coroutines.withTimeoutOrNull(9_000) { cloud.recoverAfterRestart() } } finally { pending.finish() }
        }
    }
}
