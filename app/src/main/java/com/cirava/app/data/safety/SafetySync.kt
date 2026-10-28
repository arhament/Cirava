package com.cirava.app.data.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.contract.v1.PushKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Brings the server's safety state onto this phone (recovery audit R1, R6).
 *
 * When: whenever a signed-in app comes to the foreground, and whenever the server wakes this phone
 * about a circle's safety ([PushKeys.TARGET_SAFETY]). Each pass reads every circle the account is in,
 * then evaluates deadlines — in that order, so a check-in the server already completed on arrival is
 * adopted before this phone can decide on its own clock that it was missed.
 *
 * Event-driven like the rest of the app: nothing polls and nothing is scheduled. Without a backend
 * there is no gateway and a pass is a no-op that says so ([SafetyService.syncFromServer] returns false).
 */
@Singleton
class SafetySync @Inject constructor(
    private val identity: IdentityRepository,
    private val circles: CircleRepository,
    private val safety: SafetyService,
    private val push: RemotePushDelivery,
    private val foreground: AppForegroundState,
    private val scope: CoroutineScope
) {
    private val one = Mutex()
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            // Settled first, for the reason CircleSync records: the session flow starts at a placeholder.
            identity.awaitSessionState()
            combine(identity.sessionState, foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (state, inForeground) ->
                if (state is SessionState.Authenticated && inForeground) syncAll()
            }
        }
        scope.launch {
            push.wakeUps.collect { w -> if (w.targetType == PushKeys.TARGET_SAFETY) syncAll(CircleId(w.targetId)) }
        }
    }

    /** One pass; concurrent calls queue rather than interleave. [only] narrows it to one circle. */
    suspend fun syncAll(only: CircleId? = null) = one.withLock {
        val account = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@withLock
        val mine = circles.observeCirclesFor(account).first().map { it.id }
        // A wake-up for a circle this phone does not know yet still deserves the read: the server
        // authorizes it, and the circle list catches up on its own refresh.
        val targets = if (only != null) listOf(only) else mine
        targets.forEach { safety.syncFromServer(account, it) }
        safety.evaluateDeadlines()
    }
}
