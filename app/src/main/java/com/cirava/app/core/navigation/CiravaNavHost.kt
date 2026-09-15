package com.cirava.app.core.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navigation
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.features.auth.AuthEntryScreen
import com.cirava.app.features.auth.SessionScreen
import com.cirava.app.features.onboarding.OnboardingScreen

/**
 * The app's navigation graph. Three nested graphs — onboarding, auth, main — and one
 * rule: the graph a user is in always matches their [SessionState]. When the state
 * changes underneath them (sign-out, expiry) the graph follows, with the back stack
 * cleared so nothing from the previous standing is reachable by pressing back.
 *
 * Takes state and callbacks rather than a ViewModel so it can be composed in a test
 * with no DI at all.
 */
@Composable
fun CiravaNavHost(
    startGraph: String,
    sessionState: SessionState,
    attemptState: AuthAttemptState,
    onOnboardingFinished: () -> Unit,
    onSignIn: (AuthenticationMethod) -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController()
) {
    LaunchedEffect(sessionState) {
        val current = navController.currentDestination?.parent?.route ?: startGraph
        val target = when (sessionState) {
            is SessionState.Authenticated -> CiravaDestinations.Main.GRAPH
            else -> if (current == CiravaDestinations.Onboarding.GRAPH) current
            else CiravaDestinations.Auth.GRAPH
        }
        if (target != current) {
            navController.navigate(target) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = startGraph,
        modifier = modifier
    ) {
        navigation(
            route = CiravaDestinations.Onboarding.GRAPH,
            startDestination = CiravaDestinations.Onboarding.INTRO
        ) {
            composable(CiravaDestinations.Onboarding.INTRO) {
                OnboardingScreen(
                    onFinished = {
                        onOnboardingFinished()
                        navController.navigate(CiravaDestinations.Auth.GRAPH) {
                            popUpTo(CiravaDestinations.Onboarding.GRAPH) { inclusive = true }
                        }
                    }
                )
            }
        }

        navigation(
            route = CiravaDestinations.Auth.GRAPH,
            startDestination = CiravaDestinations.Auth.ENTRY
        ) {
            composable(CiravaDestinations.Auth.ENTRY) {
                AuthEntryScreen(
                    sessionState = sessionState,
                    attemptState = attemptState,
                    onSignIn = onSignIn
                )
            }
        }

        navigation(
            route = CiravaDestinations.Main.GRAPH,
            startDestination = CiravaDestinations.Main.SESSION
        ) {
            composable(CiravaDestinations.Main.SESSION) {
                val session = (sessionState as? SessionState.Authenticated)?.session
                if (session != null) {
                    SessionScreen(session = session, onSignOut = onSignOut)
                }
            }
        }
    }
}
