package com.cirava.app.data.push

import com.cirava.app.core.text.res
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.PushState
import com.cirava.app.domain.notification.PushWakeUp
import com.cirava.app.domain.notification.RemotePushDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.Clock
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where this phone's push address comes from. The Firebase implementation hands over
 * the token the platform issued and every rotation of it; [failure] says why there is
 * none (no Play services, no Firebase settings on this build).
 */
interface PushTokenSource {
    val token: StateFlow<String?>
    val failure: StateFlow<UiText?>
    fun start()
}

/**
 * The phone's side of push (docs/adr/0036). Registers the platform's token with the
 * server for the current session — again whenever the token rotates or a new session
 * appears, with backoff while the server cannot be reached — and turns a received
 * wake-up into one [CircleSyncSource.refresh], so the fact arrives through the same
 * cache and the same event pipeline as everything else. Says honestly, as [state],
 * whether the server can wake this phone at all.
 */
@Singleton
class PushGateway @Inject constructor(
    private val identity: IdentityRepository,
    private val session: SessionAccess,
    api: Optional<PushApi>,
    private val tokens: PushTokenSource,
    private val sync: CircleSyncSource,
    private val clock: Clock,
    private val scope: CoroutineScope
) : RemotePushDelivery {
    private val api: PushApi? = api.orElse(null)
    private val received = MutableSharedFlow<PushWakeUp>(extraBufferCapacity = 32)
    override val wakeUps: Flow<PushWakeUp> = received.asSharedFlow()
    private val mutableState = MutableStateFlow<PushState>(PushState.Unavailable(NO_BACKEND))
    override val state: StateFlow<PushState> = mutableState.asStateFlow()
    private var job: Job? = null

    fun start() {
        if (job != null) return
        val api = api ?: run { mutableState.value = PushState.Unavailable(NO_BACKEND); return }
        tokens.start()
        job = scope.launch {
            combine(identity.sessionState, tokens.token, tokens.failure) { s, t, f -> Triple(s, t, f) }.distinctUntilChanged().collectLatest { (state, token, failure) ->
                when {
                    state !is SessionState.Authenticated -> mutableState.value = PushState.SignedOut
                    failure != null -> mutableState.value = PushState.Unavailable(failure)
                    token == null -> mutableState.value = PushState.AwaitingToken
                    else -> register(api, token)
                }
            }
        }
    }

    /** Keeps trying until the server accepts the address or the inputs change (which cancels this attempt). */
    private suspend fun register(api: PushApi, token: String) {
        mutableState.value = PushState.Registering
        var attempt = 0
        while (true) {
            val outcome = try { session.withAccess { api.register(it, token) } } catch (e: CancellationException) { throw e } catch (_: Exception) { AccountOutcome.Offline }
            when (outcome) {
                is AccountOutcome.Ok -> { mutableState.value = PushState.Registered(clock.instant()); return }
                is AccountOutcome.Failed -> { mutableState.value = PushState.Unavailable(REFUSED); return }
                AccountOutcome.SignedOut -> { mutableState.value = PushState.SignedOut; return }
                AccountOutcome.Offline -> { mutableState.value = PushState.Registering; delay(backoffMillis(attempt++)) }
            }
        }
    }

    /**
     * A wake-up arrived: fetch the fact now, then announce the wake-up. Called by the
     * messaging service on its own thread with a bounded wait; the refresh's outcome is
     * the cache's business (offline is marked there), never a crash here.
     */
    suspend fun deliver(wakeUp: PushWakeUp): Boolean {
        val refreshed = try { sync.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        received.tryEmit(wakeUp)
        return refreshed
    }

    companion object {
        val NO_BACKEND: UiText = res(R.string.push_no_backend)
        val REFUSED: UiText = res(R.string.push_refused)
        /** 5 s, 10 s, 20 s … capped at five minutes. */
        fun backoffMillis(attempt: Int): Long = minOf(300_000L, 5_000L shl attempt.coerceIn(0, 6))
    }
}

/** No push platform on this build: every state is "unavailable", and says why. */
class NoPushTokenSource(reason: UiText) : PushTokenSource {
    override val token: StateFlow<String?> = MutableStateFlow(null)
    override val failure: StateFlow<UiText?> = MutableStateFlow(reason)
    override fun start() = Unit
}
