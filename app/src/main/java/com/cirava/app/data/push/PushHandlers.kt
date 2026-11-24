package com.cirava.app.data.push

import com.cirava.app.domain.calls.CallController
import com.cirava.app.domain.calls.CallSignal
import com.cirava.app.domain.messaging.service.MessagingService
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.contract.v1.PushKeys
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a wake-up about a message or a call does, awaited inside the window the platform grants
 * (docs/adr/0036, 2026-11-24). Safety, emergency contacts and the planner register their own.
 */
@Singleton
class PushHandlers @Inject constructor(
    private val push: RemotePushDelivery,
    private val messaging: MessagingService,
    private val calls: CallController
) {
    private var started = false

    fun start() {
        if (started) return
        started = true
        push.onWakeUp { w ->
            when (w.targetType) {
                PushKeys.TARGET_CONVERSATION -> messaging.syncOnWakeUp()
                PushKeys.TARGET_CALL -> calls.onSignal(CallSignal(w.targetId, null))
            }
        }
    }
}
