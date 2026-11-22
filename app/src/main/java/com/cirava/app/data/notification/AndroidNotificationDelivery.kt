package com.cirava.app.data.notification

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.UiText
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.cirava.app.MainActivity
import com.cirava.app.R
import com.cirava.app.domain.notification.Notification
import com.cirava.app.domain.notification.NotificationChannelKind
import com.cirava.app.domain.notification.NotificationDelivery
import com.cirava.app.domain.notification.NotificationPermissionStatus
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.NotificationTargetCodec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The only class that posts to the platform. It renders what the domain decided,
 * with the privacy defaults from docs/adr/0017 applied to every notification:
 * `VISIBILITY_PRIVATE` with a public version that names nothing, no sensitive payload
 * — only a typed target as two extras — and an *activity* content intent (no
 * trampoline through a receiver or service, as Android 12+ requires).
 */
@Singleton
class AndroidNotificationDelivery @Inject constructor(
    @param:ApplicationContext private val context: Context
) : NotificationDelivery {

    private val manager = NotificationManagerCompat.from(context)

    override fun permission(): NotificationPermissionStatus =
        if (manager.areNotificationsEnabled()) NotificationPermissionStatus.Granted else NotificationPermissionStatus.Denied

    override fun ensureChannels() {
        NotificationChannelKind.entries.forEach { kind ->
            val importance = when (kind) {
                NotificationChannelKind.General -> NotificationManager.IMPORTANCE_DEFAULT
                NotificationChannelKind.Important, NotificationChannelKind.Security, NotificationChannelKind.Safety -> NotificationManager.IMPORTANCE_HIGH
            }
            manager.createNotificationChannel(
                NotificationChannel(kind.id, context.getString(kind.title), importance).apply {
                    description = context.getString(kind.description)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                }
            )
        }
    }

    override fun show(notification: Notification, groupCount: Int, groupSummary: UiText?) {
        if (permission() == NotificationPermissionStatus.Denied) return
        val builder = base(notification.channel, notification.target)
            .setContentTitle(notification.title.resolve(context))
            .setContentText(notification.text.resolve(context))
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.text.resolve(context)))
            .setPublicVersion(publicVersion(notification.channel, notification.publicText.resolve(context)).build())
        notification.groupKey?.let { builder.setGroup(it) }
        postSafely(idFor(notification.event.id.value), builder.build())
        if (notification.groupKey != null && groupSummary != null && groupCount >= 2) {
            postSummary(notification.groupKey, notification.channel, groupSummary, notification.target)
        }
    }

    override fun showGroupSummaryOnly(groupKey: String, channel: NotificationChannelKind, groupCount: Int, groupSummary: UiText, target: NotificationTarget) {
        if (permission() == NotificationPermissionStatus.Denied) return
        postSummary(groupKey, channel, groupSummary, target)
    }

    private fun postSummary(groupKey: String, channel: NotificationChannelKind, summary: UiText, target: NotificationTarget) {
        val builder = base(channel, target)
            .setContentTitle(summary.resolve(context))
            .setGroup(groupKey)
            .setGroupSummary(true)
            .setPublicVersion(publicVersion(channel, context.getString(R.string.notification_delivery_public_summary)).build())
        postSafely(idFor("summary:$groupKey"), builder.build())
    }

    private fun base(channel: NotificationChannelKind, target: NotificationTarget): NotificationCompat.Builder =
        NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setCategory(
                when (channel) {
                    NotificationChannelKind.Security, NotificationChannelKind.Safety -> NotificationCompat.CATEGORY_STATUS
                    NotificationChannelKind.General, NotificationChannelKind.Important -> NotificationCompat.CATEGORY_SOCIAL
                }
            )
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(target))

    private fun publicVersion(channel: NotificationChannelKind, text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.ic_cirava_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

    private fun contentIntent(target: NotificationTarget): PendingIntent {
        val (type, id) = NotificationTargetCodec.encode(target)
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_TARGET
            // The target is also the intent's data. PendingIntent identity ignores extras and
            // compares data, so two targets are never merged into one PendingIntent even when
            // their request codes collide — the extras are what the activity reads; the URI
            // only makes the intent distinct and carries nothing the extras do not.
            data = Uri.Builder().scheme(TARGET_SCHEME).authority(TARGET_AUTHORITY).appendPath(type).apply { id?.let(::appendPath) }.build()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(NotificationTargetCodec.KEY_TYPE, type)
            id?.let { putExtra(NotificationTargetCodec.KEY_ID, it) }
        }
        return PendingIntent.getActivity(context, (type + (id ?: "")).hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun postSafely(id: Int, notification: android.app.Notification) {
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS was withdrawn between the check and the post. Nothing to show; nothing to log.
        }
    }

    private fun idFor(key: String): Int = key.hashCode()

    companion object {
        const val ACTION_OPEN_TARGET = "com.cirava.app.OPEN_TARGET"
        private const val TARGET_SCHEME = "cirava"
        private const val TARGET_AUTHORITY = "target"
    }
}
