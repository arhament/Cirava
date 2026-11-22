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
 * Continuous sharing (docs/adr/0040): the one way collection outlives the screen. A
 * location foreground service, started only from a person's tap while the app is
 * visible (Android 14+ refuses a location service started from the background, and so
 * does this class), with a persistent notification that names what is happening and
 * carries Stop. No `ACCESS_BACKGROUND_LOCATION`: while-in-use permission is enough for
 * a service the person started while looking. Ends on Stop, on sign-out, on the
 * session's revocation, when the last grant ends; never survives a reboot.
 */
/** The platform call behind the controller, replaceable in tests. */
interface ForegroundServiceLauncher {
    /** True when the service was started; false when the platform refused or nothing may start now. */
    fun start(): Boolean
    fun stop()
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
    private val foreground: AppForegroundState
) {
    @Inject
    constructor(@ApplicationContext context: Context, foreground: AppForegroundState) : this(AndroidForegroundServiceLauncher(context), foreground)

    private val mutableRunning = MutableStateFlow(false)
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    /** True when the service runs (or already ran). False when it may not be started from here and now: the caller falls back. */
    fun start(): Boolean {
        if (mutableRunning.value) return true
        // Android 14+ refuses a location service started from the background; so does this, before asking.
        if (!foreground.isForeground.value) return false
        val started = launcher.start()
        if (started) mutableRunning.value = true
        return started
    }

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
 * [LocationCloudService] drives. Killed by the system, it is not restarted (`START_NOT_STICKY`):
 * continuous sharing ends and the person is told by the state line, not resumed behind their back.
 */
@AndroidEntryPoint
class ContinuousSharingService : Service() {
    @Inject lateinit var controller: ContinuousSharingController
    @Inject lateinit var cloud: LocationCloudService
    @Inject lateinit var scope: kotlinx.coroutines.CoroutineScope

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Stop means stop sharing, not merely stop the service: the switch goes off and the server withdraws the point.
            scope.launch { cloud.stopSharing() }
            controller.stop(); stopSelf(); return START_NOT_STICKY
        }
        ensureChannel()
        val notification = build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(NOTIFICATION_ID, notification)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        controller.serviceStopped()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.continuous_sharing_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.continuous_sharing_channel_description)
                setShowBadge(false)
            })
        }
    }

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
    }
}
