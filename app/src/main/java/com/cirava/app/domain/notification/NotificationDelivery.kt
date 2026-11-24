package com.cirava.app.domain.notification

import com.cirava.app.core.text.UiText
import com.cirava.app.domain.event.CiravaEvent
import kotlinx.coroutines.flow.Flow

/** Whether the platform will show anything at all right now. */
enum class NotificationPermissionStatus {
    Granted,
    Denied
}

/**
 * The platform boundary for system notifications. The only implementation is local
 * (`AndroidNotificationDelivery`); [RemotePushDelivery] is the wake-up boundary a server
 * uses to make this phone fetch a fact (docs/adr/0036).
 */
interface NotificationDelivery {
    fun permission(): NotificationPermissionStatus

    /** Creates the product channels once. Safe to call repeatedly. */
    fun ensureChannels()

    /** Posts a line and, when [groupKey] is set, refreshes that group's summary with [groupCount] and [groupSummary]. */
    fun show(notification: Notification, groupCount: Int, groupSummary: UiText?)

    /** Refreshes only the group summary — the "folded" outcome. */
    fun showGroupSummaryOnly(groupKey: String, channel: NotificationChannelKind, groupCount: Int, groupSummary: UiText, target: NotificationTarget)
}

/**
 * A wake-up a server pushed to this phone (docs/adr/0036): which event, and what it is
 * about. Never content — the phone fetches the fact over an authenticated call and the
 * fact enters the same pipeline as a local one: authorization, then policy.
 */
data class PushWakeUp(val eventId: String, val targetType: String, val targetId: String)

/** Whether this phone can be woken by the server, honestly. */
sealed interface PushState {
    /** This build has no push platform configured (no Firebase settings) or no backend. Updates arrive when the app is opened. */
    data class Unavailable(val reason: UiText) : PushState
    /** Nobody is signed in on this phone, so there is nobody to wake. */
    data object SignedOut : PushState
    /** The platform has not handed over an address yet (first start). */
    data object AwaitingToken : PushState
    /** The address is known but the server has not accepted it yet (offline, not signed in). */
    data object Registering : PushState
    /** The server accepted this phone's address for the current session. */
    data class Registered(val at: java.time.Instant) : PushState
}

/**
 * The remote push boundary. The FCM implementation (`data/push/FcmPushGateway`) is bound
 * only when the build carries Firebase settings; otherwise a stub reports
 * [PushState.Unavailable] and the circle list says updates arrive on open.
 */
interface RemotePushDelivery {
    /** Every wake-up received, after the work it triggered has been attempted. For screens; not for work. */
    val wakeUps: Flow<PushWakeUp>
    val state: kotlinx.coroutines.flow.StateFlow<PushState>

    /**
     * Work a wake-up must do before the platform may put the process back to sleep (2026-11-24). Every
     * handler is called for every wake-up, with the session already read, and is waited for.
     *
     * Not a collector of [wakeUps]: when a wake-up starts the process, collectors launched by the
     * application may not be subscribed yet and the saved session not read yet, and the wake-up is then
     * heard by nobody. A missed check-in lost that way is a notification that never appears.
     */
    fun onWakeUp(handler: suspend (PushWakeUp) -> Unit)

    /**
     * A wake-up that came another way — over the open connection — handled exactly as a pushed one. Hearing
     * the same one twice is harmless: each handler re-reads what the server says now.
     */
    suspend fun deliver(wakeUp: PushWakeUp): Boolean = false
}
