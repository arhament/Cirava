package com.cirava.app.features.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cirava.app.core.navigation.RouteResolver
import com.cirava.app.data.onboarding.OnboardingStateStore
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Where the app should start, and what the identity-related screens need.
 *
 * "Not yet known" is a gate concern, so it lives here as [GateState.Resolving] rather
 * than as an extra member of [SessionState], which describes a session, not a UI.
 */
sealed interface GateState {
    data object Resolving : GateState
    data class Ready(val startGraph: String) : GateState
}

@HiltViewModel
class SessionGateViewModel @Inject constructor(
    private val identity: IdentityRepository,
    private val onboarding: OnboardingStateStore
) : ViewModel() {

    private val gate = MutableStateFlow<GateState>(GateState.Resolving)
    val gateState: StateFlow<GateState> = gate.asStateFlow()

    val sessionState: StateFlow<SessionState> get() = identity.sessionState

    private val attempt = MutableStateFlow<AuthAttemptState>(AuthAttemptState.Idle)
    val attemptState: StateFlow<AuthAttemptState> = attempt.asStateFlow()

    init {
        viewModelScope.launch {
            val state = identity.awaitSessionState()
            gate.value = GateState.Ready(RouteResolver.startGraph(state, onboarding.completed))
        }
    }

    fun completeOnboarding() {
        onboarding.completed = true
    }

    fun signIn(method: AuthenticationMethod) {
        viewModelScope.launch {
            attempt.value = AuthAttemptState.InProgress(method)
            attempt.value = identity.beginSignIn(method)
        }
    }

    fun signOut() {
        viewModelScope.launch {
            identity.signOut()
            attempt.value = AuthAttemptState.Idle
        }
    }
}
