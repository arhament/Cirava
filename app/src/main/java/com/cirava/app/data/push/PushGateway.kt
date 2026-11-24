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
import com.cirava.contract.v1.PushKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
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
    private val handlers = CopyOnWriteArrayList<suspend (PushWakeUp) -> Unit>()
    private var job: Job? = null

    override fun onWakeUp(handler: suspend (PushWakeUp) -> Unit) { handlers += handler }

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
     * A wake-up arrived: do the work it asks for now, then announce it. Called by the messaging service
     * on its own thread with a bounded wait, and returns only when the work is finished — the platform
     * may stop the process as soon as it does.
     *
     * In this order, each for a reason found by reading this path on 2026-11-24:
     *  1. The saved session is read. A wake-up that starts the process runs before anything else has
     *     read it, and every handler would have concluded that nobody is signed in and done nothing.
     *  2. The circles are refreshed, briefly: a notification names a circle and is authorized against
     *     it. Not for a call, nor for what names no circle: measured on the phone, a sleeping network spent
     *     the whole allowance here before an emergency contact would have heard anything.
     *  3. Every handler runs and is waited for. One failing never stops another.
     */
    override suspend fun deliver(wakeUp: PushWakeUp): Boolean {
        if (identity.awaitSessionState() !is SessionState.Authenticated) { received.tryEmit(wakeUp); return false }
        val refreshed = wakeUp.targetType in NO_CIRCLE_NEEDED || withTimeoutOrNull(CIRCLE_REFRESH_MILLIS) { quietly { sync.refresh() } } ?: false
        coroutineScope { handlers.map { handler -> launch { quietly { handler(wakeUp); true } } }.joinAll() }
        received.tryEmit(wakeUp)
        return refreshed
    }

    private suspend fun quietly(work: suspend () -> Boolean): Boolean =
        try { work() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    companion object {
        val NO_BACKEND: UiText = res(R.string.push_no_backend)
        val REFUSED: UiText = res(R.string.push_refused)
        /** The circle refresh may use this much of the platform's window; the fact itself gets the rest. */
        const val CIRCLE_REFRESH_MILLIS = 3_000L
        val NO_CIRCLE_NEEDED: Set<String> = setOf(PushKeys.TARGET_CALL, PushKeys.TARGET_CONTACT_ALERT, PushKeys.TARGET_CONTACT_REQUEST, PushKeys.TARGET_AUTOMATION)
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
