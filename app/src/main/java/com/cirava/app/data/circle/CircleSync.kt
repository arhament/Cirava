package com.cirava.app.data.circle

import com.cirava.app.data.circle.BackendCircleCommands.Companion.toServerView
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the circle cache honest (docs/adr/0034): pulls the server's snapshot when a
 * session appears and whenever the app returns to the foreground, marks the cache
 * offline when the pull fails, and wipes it when the session ends. Pull only — push
 * arrives with FCM in 11e, and the same [refresh] is what a push will trigger.
 * Without a configured backend the cache is simply the local store, and says so.
 */
@Singleton
class CircleSync @Inject constructor(
    private val identity: IdentityRepository,
    private val cache: CachedCircleRepository,
    api: Optional<CircleApi>,
    private val session: SessionAccess,
    private val foreground: AppForegroundState,
    private val clock: Clock,
    private val scope: CoroutineScope
) : CircleSyncSource {
    private val api: CircleApi? = api.orElse(null)
    override val state: StateFlow<CircleSyncState> get() = cache.syncState
    private val one = Mutex()
    private var job: Job? = null

    fun start() {
        if (job != null) return
        if (api == null) { cache.markLocalOnly(); return }
        job = scope.launch {
            // Settle the stored session first, for the reason `MessagingService.start` records at
            // length: `sessionState` begins at the `Unauthenticated` placeholder and the stored
            // session is restored asynchronously, so a collector that starts reacting at once sees
            // "nobody is signed in" before anyone has looked. Here that reached `cache.clear()`,
            // which deletes the Keystore cache record — so every cold start threw away this phone's
            // circles and left the app with nothing to show until a network refresh succeeded.
            //
            // The same defect, in the same shape, as the one the Phase 17 offline gate found in
            // messaging; found by grepping the other `sessionState` collectors for a destructive
            // branch rather than by it being reported.
            identity.awaitSessionState()
            combine(identity.sessionState, foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (state, inForeground) ->
                when (state) {
                    is SessionState.Authenticated -> if (inForeground) refresh()
                    SessionState.Unauthenticated, SessionState.Revoked, SessionState.RecoveryRequired, SessionState.Locked -> cache.clear()
                    is SessionState.Expired -> Unit // the person may sign in again; what they last saw stays until then
                }
            }
        }
    }

    /** One pull; concurrent calls share it. Returns true when the cache now reflects the server. */
    override suspend fun refresh(): Boolean {
        val api = api ?: return false
        return one.withLock {
            val account = (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId ?: return@withLock false
            cache.markSyncing()
            try {
                when (val r = session.withAccess { api.snapshot(it) }) {
                    is AccountOutcome.Ok -> { cache.applyViews(account, r.value.circles.map { it.toServerView() }, clock.instant()); true }
                    else -> { cache.markOffline(); false }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                cache.markOffline(); false
            }
        }
    }
}
