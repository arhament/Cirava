package com.cirava.app.data.calls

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
import com.cirava.app.domain.calls.CallController
import com.cirava.app.domain.calls.CallPhase
import com.cirava.app.domain.notification.AppForegroundState
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What Android must be told while a call exists (docs/adr/0050): a foreground service while this phone
 * is in a call, so the microphone keeps working with the screen off; and a call notification while it
 * rings and the app is not in front. Both say what is actually happening, nothing more.
 */
@Singleton
class CallPresence @Inject constructor(
    @ApplicationContext private val context: Context,
    private val calls: CallController,
    private val foreground: AppForegroundState,
    private val scope: CoroutineScope
) {
    fun start() {
        scope.launch {
            combine(calls.state, foreground.isForeground) { s, fg -> s.phase to fg }.distinctUntilChanged().collect { (phase, inFront) ->
                val inCall = phase is CallPhase.Calling || phase is CallPhase.Connecting || phase is CallPhase.Connected
                if (inCall) OngoingCallService.start(context, calls.state.value.video) else OngoingCallService.stop(context)
                if (phase is CallPhase.Incoming && !inFront) ringing(phase) else cancelRinging()
            }
        }
    }

    private fun ringing(phase: CallPhase.Incoming) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(RING_CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(RING_CHANNEL, context.getString(R.string.call_presence_ring_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.call_presence_ring_channel_description)
            })
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE
        )
        val video = phase.call.media == com.cirava.contract.v1.CallMedia.VIDEO
        val notification = NotificationCompat.Builder(context, RING_CHANNEL)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setContentTitle(context.getString(if (video) R.string.call_presence_incoming_video else R.string.call_presence_incoming))
            .setContentText(context.getString(R.string.call_presence_incoming_text))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        manager.notify(RING_ID, notification)
    }

    private fun cancelRinging() {
        context.getSystemService(NotificationManager::class.java).cancel(RING_ID)
    }

    companion object {
        const val RING_CHANNEL = "cirava.calls.ringing"
        const val RING_ID = 4130
    }
}

/**
 * The foreground service a call needs (microphone, and camera for video). A lifetime only: the call
 * itself lives in [CallController]. Its notification says a call is in progress and opens it.
 */
@AndroidEntryPoint
class OngoingCallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val video = intent?.getBooleanExtra(EXTRA_VIDEO, false) ?: false
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.call_presence_ongoing_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.call_presence_ongoing_channel_description)
                setShowBadge(false)
            })
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setContentTitle(getString(if (video) R.string.call_presence_ongoing_video else R.string.call_presence_ongoing))
            .setContentText(getString(R.string.call_presence_ongoing_text))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .build()
        val canCamera = video && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val canMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!canMic) { stopSelf(); return START_NOT_STICKY }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or (if (canCamera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    companion object {
        const val CHANNEL = "cirava.calls.ongoing"
        const val NOTIFICATION_ID = 4131
        private const val EXTRA_VIDEO = "video"

        fun start(context: Context, video: Boolean) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, OngoingCallService::class.java).putExtra(EXTRA_VIDEO, video)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OngoingCallService::class.java))
        }
    }
}
