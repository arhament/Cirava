package com.cirava.app.core.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navigation
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.AuthenticationMethod
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.features.auth.AuthEntryScreen
import com.cirava.app.features.auth.SessionScreen
import com.cirava.app.features.circles.CircleCopy
import com.cirava.app.features.circles.CircleDetailScreen
import com.cirava.app.features.circles.CirclesHost
import com.cirava.app.features.circles.CirclesMessage
import com.cirava.app.features.circles.CirclesOverviewScreen
import com.cirava.app.features.circles.CreateCircleScreen
import com.cirava.app.features.circles.InviteMemberScreen
import com.cirava.app.features.location.LocationHost
import com.cirava.app.features.location.LocationScreen
import com.cirava.app.features.onboarding.OnboardingScreen

/**
 * The app's navigation graph. Three nested graphs — onboarding, auth, main — and one
 * rule: the graph a user is in always matches their [SessionState]. When the state
 * changes underneath them (sign-out, expiry) the graph follows, with the back stack
 * cleared so nothing from the previous standing is reachable by pressing back.
 *
 * Takes state, callbacks and hosts ([CirclesHost], [LocationHost]) rather than ViewModels so it can be
 * composed in a test with no DI at all.
 */
@Composable
fun CiravaNavHost(
    startGraph: String,
    sessionState: SessionState,
    attemptState: AuthAttemptState,
    circles: CirclesHost,
    location: LocationHost,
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

    val snackbar = remember { SnackbarHostState() }
    val message by circles.message.collectAsStateWithLifecycle()
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        snackbar.showSnackbar(
            when (m) {
                is CirclesMessage.Success -> m.text
                is CirclesMessage.Failure -> CircleCopy.error(m.error)
            }
        )
        circles.clearMessage()
    }

    Box(modifier = modifier) {
        NavHost(
            navController = navController,
            startDestination = startGraph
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
                startDestination = CiravaDestinations.Main.CIRCLES
            ) {
                composable(CiravaDestinations.Main.CIRCLES) {
                    val overview by circles.overview.collectAsStateWithLifecycle()
                    CirclesOverviewScreen(
                        state = overview,
                        now = circles.now(),
                        onCreate = { navController.navigate(CiravaDestinations.Main.CREATE_CIRCLE) },
                        onOpen = { id -> navController.navigate(CiravaDestinations.Main.circleDetail(id.value)) },
                        onOpenAccount = { navController.navigate(CiravaDestinations.Main.SESSION) },
                        onOpenLocation = { navController.navigate(CiravaDestinations.Main.LOCATION) }
                    )
                }

                composable(CiravaDestinations.Main.CREATE_CIRCLE) {
                    val created by circles.created.collectAsStateWithLifecycle()
                    LaunchedEffect(created) {
                        val id = created ?: return@LaunchedEffect
                        circles.consumeCreated()
                        navController.navigate(CiravaDestinations.Main.circleDetail(id.value)) {
                            popUpTo(CiravaDestinations.Main.CREATE_CIRCLE) { inclusive = true }
                        }
                    }
                    CreateCircleScreen(
                        now = circles.now(),
                        onCreate = circles::createCircle,
                        onCancel = { navController.popBackStack() }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.CIRCLE_DETAIL,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CIRCLE_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = CircleId(entry.arguments!!.getString(CiravaDestinations.Main.CIRCLE_ID_ARG)!!)
                    LaunchedEffect(id) { circles.select(id) }
                    val detail by circles.detail.collectAsStateWithLifecycle()
                    CircleDetailScreen(
                        state = detail,
                        now = circles.now(),
                        onBack = { navController.popBackStack() },
                        onInvite = { navController.navigate(CiravaDestinations.Main.circleInvite(id.value)) },
                        onLeave = { circles.leave(id); navController.popBackStack() },
                        onDissolve = { circles.dissolve(id); navController.popBackStack() },
                        onRemove = { target -> circles.remove(id, target) },
                        onConfirm = { target -> circles.confirm(id, target) },
                        onChangeRole = { target, role -> circles.changeRole(id, target, role) },
                        onTransferOwnership = { target -> circles.transferOwnership(id, target) }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.CIRCLE_INVITE,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CIRCLE_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = CircleId(entry.arguments!!.getString(CiravaDestinations.Main.CIRCLE_ID_ARG)!!)
                    LaunchedEffect(id) { circles.select(id) }
                    val detail by circles.detail.collectAsStateWithLifecycle()
                    InviteMemberScreen(
                        state = detail,
                        now = circles.now(),
                        onBack = { navController.popBackStack() },
                        onCreateLink = { circles.createInvitationLink(id) },
                        onRevoke = circles::revokeInvitation
                    )
                }

                composable(CiravaDestinations.Main.LOCATION) {
                    LocationScreen(host = location, onBack = { navController.popBackStack() })
                }

                composable(CiravaDestinations.Main.SESSION) {
                    val session = (sessionState as? SessionState.Authenticated)?.session
                    if (session != null) {
                        SessionScreen(session = session, onSignOut = onSignOut)
                    }
                }
            }
        }

        SnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}
