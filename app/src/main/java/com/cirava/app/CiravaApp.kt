package com.cirava.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.features.auth.GateState
import com.cirava.app.features.auth.SessionGateViewModel

/**
 * Root of the composable tree. Waits for the launch gate to resolve, then hands the
 * answer to the navigation host. While resolving it renders nothing: the window
 * background is already the theme background, so the user sees a steady surface
 * rather than a placeholder that gets replaced.
 */
@Composable
fun CiravaApp(viewModel: SessionGateViewModel = viewModel()) {
    val gate by viewModel.gateState.collectAsStateWithLifecycle()
    val sessionState by viewModel.sessionState.collectAsStateWithLifecycle()
    val attemptState by viewModel.attemptState.collectAsStateWithLifecycle()

    when (val current = gate) {
        GateState.Resolving -> Unit
        is GateState.Ready -> CiravaNavHost(
            startGraph = current.startGraph,
            sessionState = sessionState,
            attemptState = attemptState,
            onOnboardingFinished = viewModel::completeOnboarding,
            onSignIn = viewModel::signIn,
            onSignOut = viewModel::signOut
        )
    }
}
