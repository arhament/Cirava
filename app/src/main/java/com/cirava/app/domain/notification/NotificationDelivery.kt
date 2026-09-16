package com.cirava.app.domain.notification

import com.cirava.app.domain.event.CiravaEvent
import kotlinx.coroutines.flow.Flow

/** Whether the platform will show anything at all right now. */
enum class NotificationPermissionStatus {
    Granted,
    Denied
}

/**
 * The platform boundary for system notifications. The only implementation is local
 * (`AndroidNotificationDelivery`); [RemotePushDelivery] names the future boundary and
 * has no implementation, because there is no backend to push from.
 */
interface NotificationDelivery {
    fun permission(): NotificationPermissionStatus

    /** Creates the product channels once. Safe to call repeatedly. */
    fun ensureChannels()

    /** Posts a line and, when [groupKey] is set, refreshes that group's summary with [groupCount] and [groupSummary]. */
    fun show(notification: Notification, groupCount: Int, groupSummary: String?)

    /** Refreshes only the group summary — the "folded" outcome. */
    fun showGroupSummaryOnly(groupKey: String, channel: NotificationChannelKind, groupCount: Int, groupSummary: String, target: NotificationTarget)
}

/**
 * BACKEND REQUIRED. Remote push (FCM or otherwise) will implement this once a server
 * exists to send anything; the policy above it is unchanged by where an event came
 * from. Deliberately has no implementation and no dependency in this phase.
 */
interface RemotePushDelivery {
    /** Events a server pushed to this device. They enter the same pipeline as local ones: authorization, then policy. */
    val remoteEvents: Flow<CiravaEvent>
}
