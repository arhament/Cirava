package com.cirava.app.features.auth

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.core.navigation.RouteResolver
import com.cirava.app.data.onboarding.OnboardingStateStore
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.PasskeyCeremonyStart
import com.cirava.app.domain.identity.SessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/**
 * Where the app should start, and what the identity-related screens need.
 *
 * "Not yet known" is a gate concern, so it lives here as [GateState.Resolving] rather
 * than as an extra member of [SessionState], which describes a session, not a UI.
 * Sign-in is driven from here too: one attempt at a time, its state visible to the
 * auth screen, its outcome visible to everything through [sessionState].
 */
sealed interface GateState {
    data object Resolving : GateState
    data class Ready(val startGraph: String) : GateState
}

@HiltViewModel
class SessionGateViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val onboarding: OnboardingStateStore,
    private val safetySync: com.cirava.app.data.safety.SafetySync
) : ViewModel() {

    private val gate = MutableStateFlow<GateState>(GateState.Resolving)
    val gateState: StateFlow<GateState> = gate.asStateFlow()

    val sessionState: StateFlow<SessionState> get() = identity.sessionState

    private val attempt = MutableStateFlow<AuthAttemptState>(AuthAttemptState.Idle)
    val attemptState: StateFlow<AuthAttemptState> = attempt.asStateFlow()

    private val passkeys = PasskeyCeremonyRunner()
    private val oneAttempt = Mutex()

    init {
        viewModelScope.launch {
            val state = identity.awaitSessionState()
            gate.value = GateState.Ready(RouteResolver.startGraph(state, onboarding.completed))
        }
    }

    fun completeOnboarding() {
        onboarding.completed = true
    }

    /** Step one of email sign-in: ask for a code. The attempt state becomes AwaitingCode on success. */
    fun requestEmailCode(email: String) {
        viewModelScope.launch {
            oneAttempt.withLock {
                attempt.value = AuthAttemptState.InProgress(AuthenticationMethod.EmailCode)
                attempt.value = identity.startEmailSignIn(email)
            }
        }
    }

    /** Step two: prove the code. A failure keeps the person on the code step unless the code is spent. */
    fun verifyEmailCode(code: String) {
        viewModelScope.launch {
            oneAttempt.withLock {
                val awaiting = attempt.value as? AuthAttemptState.AwaitingCode ?: return@withLock
                attempt.value = AuthAttemptState.InProgress(AuthenticationMethod.EmailCode)
                val result = identity.verifyEmailCode(code)
                attempt.value = when (result) {
                    is AuthAttemptState.Failed -> if (result.reason == com.cirava.app.domain.identity.AuthFailure.InvalidCode || result.reason == com.cirava.app.domain.identity.AuthFailure.NetworkUnavailable) {
                        // Still on the code step: the code may yet be right, or the network may come back.
                        AuthAttemptState.AwaitingCode(awaiting.email, awaiting.expiresAt).also { lastCodeFailure.value = result.reason }
                    } else result
                    else -> result
                }
                if (result !is AuthAttemptState.Failed) lastCodeFailure.value = null
                // A code arrived and worked, so this is the one moment the offer below makes sense
                // (docs/adr/0046): the person has just typed a six-digit code out of their email and
                // does not need convincing that there is a better way.
                if (result is AuthAttemptState.Idle) offerPasskey.value = true
            }
        }
    }

    /**
     * Whether to offer enrolling a passkey, having just signed in with an email code.
     *
     * Kept in memory on purpose: it is a nudge, not a setting, and it must not survive being declined.
     * Enrolment also lives permanently in the account screen, so declining loses nothing — which is why
     * this can be a single offer rather than a recurring prompt.
     */
    private val offerPasskey = MutableStateFlow(false)
    val passkeyOffer: StateFlow<Boolean> = offerPasskey.asStateFlow()

    fun dismissPasskeyOffer() { offerPasskey.value = false }

    /** The most recent failure on the code step, shown beside the field while the person retries. */
    private val lastCodeFailure = MutableStateFlow<com.cirava.app.domain.identity.AuthFailure?>(null)
    val codeFailure: StateFlow<com.cirava.app.domain.identity.AuthFailure?> = lastCodeFailure.asStateFlow()

    /** Runs a passkey sign-in ceremony on this device. [activity] is used for the ceremony's UI only. */
    fun signInWithPasskey(activity: Context) {
        viewModelScope.launch {
            oneAttempt.withLock {
                attempt.value = AuthAttemptState.InProgress(AuthenticationMethod.Passkey)
                val start = identity.startPasskeySignIn()
                attempt.value = when (start) {
                    is PasskeyCeremonyStart.NotStarted -> start.state
                    is PasskeyCeremonyStart.Ready -> when (val outcome = passkeys.get(activity, start.ceremony.optionsJson)) {
                        is PasskeyCeremonyRunner.Outcome.Failed -> AuthAttemptState.Failed(outcome.reason)
                        is PasskeyCeremonyRunner.Outcome.Credential -> identity.completePasskeySignIn(start.ceremony.challengeId, outcome.json)
                    }
                }
            }
        }
    }

    /** Back to the start of sign-in; nothing is sent. */
    fun cancelSignIn() {
        viewModelScope.launch {
            oneAttempt.withLock {
                identity.cancelSignIn()
                lastCodeFailure.value = null
                attempt.value = AuthAttemptState.Idle
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            // Signing out removes this phone's safety records; hand the server anything it has not had first.
            safetySync.flushBeforeSignOut()
            identity.signOut()
            attempt.value = AuthAttemptState.Idle
        }
    }
}
