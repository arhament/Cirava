package com.cirava.app.data.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.safety.service.SafetyService
import com.cirava.contract.v1.PushKeys
import com.cirava.app.data.location.cloud.DeviceSituationSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    private val device: DeviceSituationSource,
    private val scope: CoroutineScope,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) {
    private val one = Mutex()
    private var started = false
    private var retrying: Job? = null

    fun start() {
        if (started) return
        started = true
        scope.launch {
            // Settled first, for the reason CircleSync records: the session flow starts at a placeholder.
            identity.awaitSessionState()
            combine(identity.sessionState, foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (state, inForeground) ->
                if (state !is SessionState.Authenticated || !inForeground) return@collectLatest
                // Once now, and again whenever the circle list changes. Found on the phone: on a cold
                // start the pass ran before the circles had loaded, read nothing, and a cancel made
                // offline waited minutes for the background job instead of going at once.
                circles.observeCirclesFor(state.session.accountId)
                    .map { list -> list.map { it.id }.toSet() }
                    .distinctUntilChanged()
                    .collect { syncAll() }
            }
        }
        scope.launch {
            push.wakeUps.collect { w -> if (w.targetType == PushKeys.TARGET_SAFETY) syncAll(CircleId(w.targetId)) }
        }
        // ...and hand it to a persisted system job too, which keeps trying with the app closed, after
        // the process dies and after a reboot. Whichever gets there first delivers; the other finds nothing.
        scope.launch { safety.unsentToServer.collect { if (it) SafetyDeliveryJob.schedule(context) } }
        // Something this phone did has not reached the server: try again while the app is open,
        // backing off, and at once when the network comes back. Only while something is waiting —
        // with nothing unsent this never runs, so it is not a poll.
        scope.launch {
            var hadNetwork = device.networkAvailable.value
            combine(safety.unsentToServer, foreground.isForeground, device.networkAvailable) { u, f, n -> Triple(u, f, n) }
                .distinctUntilChanged().collect { (waiting, inForeground, network) ->
                    val networkReturned = network && !hadNetwork
                    hadNetwork = network
                    if (!waiting || !inForeground) return@collect
                    if (networkReturned) retrying?.cancel()
                    if (retrying?.isActive != true) retrying = scope.launch { retryUnsent() }
                }
        }
    }

    private suspend fun retryUnsent() {
        var wait = FIRST_RETRY_MILLIS
        while (true) {
            delay(wait)
            if (!foreground.isForeground.value) return
            if (deliverUnsent()) return
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MILLIS)
        }
    }

    /** One resend pass over every circle; true when nothing this phone did is still waiting. */
    suspend fun deliverUnsent(): Boolean = one.withLock {
        val account = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@withLock true
        safety.deliverUnsent(account, circles.observeCirclesFor(account).first().map { it.id })
    }

    /**
     * The background job's pass: in a process started only to run it, the signed-in session is read
     * first. True when nothing is left to send (or nobody is signed in), false to be retried later.
     */
    suspend fun deliverUnsentInBackground(): Boolean {
        if (identity.awaitSessionState() !is SessionState.Authenticated) return true
        return deliverUnsent()
    }

    /**
     * Called before signing out, while the session can still reach the server: signing out removes
     * this phone's safety records, so anything unsent would otherwise be lost — and a cancelled
     * check-in the server never heard about becomes an alarm about somebody who is fine.
     */
    suspend fun flushBeforeSignOut() {
        if (!safety.unsentToServer.value) return
        withTimeoutOrNull(SIGN_OUT_FLUSH_MILLIS) { deliverUnsent() }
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

    private companion object {
        const val FIRST_RETRY_MILLIS = 15_000L
        const val MAX_RETRY_MILLIS = 300_000L
        const val SIGN_OUT_FLUSH_MILLIS = 10_000L
    }
}
