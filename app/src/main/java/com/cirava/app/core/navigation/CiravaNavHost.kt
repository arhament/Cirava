package com.cirava.app.core.navigation

import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.navigation.compose.currentBackStackEntryAsState
import com.cirava.app.features.auth.AccountUiState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AuthAttemptState
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.notification.TargetResolution
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.identity.AuthFailure
import com.cirava.app.data.circle.CircleSyncState
import com.cirava.app.features.circles.CircleCopy
import com.cirava.app.features.circles.JoinCircleScreen
import com.cirava.app.features.auth.AccountHost
import com.cirava.app.features.auth.AccountMessage
import com.cirava.app.features.auth.AuthActions
import com.cirava.app.features.auth.AuthEntryScreen
import com.cirava.app.features.auth.SessionScreen
import com.cirava.app.features.circles.CircleDetailScreen
import com.cirava.app.features.circles.CirclesHost
import com.cirava.app.features.circles.CirclesMessage
import com.cirava.app.features.circles.CirclesOverviewScreen
import com.cirava.app.features.circles.CreateCircleScreen
import com.cirava.app.features.circles.InviteMemberScreen
import com.cirava.app.features.driving.DrivingCopy
import com.cirava.app.features.driving.DrivingHomeScreen
import com.cirava.app.features.driving.DrivingHost
import com.cirava.app.features.driving.DrivingMessage
import com.cirava.app.features.driving.DrivingOverviewState
import com.cirava.app.features.driving.DrivingSettingsScreen
import com.cirava.app.features.location.LocationHost
import com.cirava.app.features.location.LocationScreen
import com.cirava.app.features.map.MapEvent
import com.cirava.app.features.map.MapHost
import com.cirava.app.features.map.MapScreen
import com.cirava.app.features.messaging.ConversationDetailScreen
import com.cirava.app.features.messaging.ConversationSettingsScreen
import com.cirava.app.features.messaging.ConversationsScreen
import com.cirava.app.features.messaging.ConversationsState
import com.cirava.app.features.messaging.MessagingHost
import com.cirava.app.features.messaging.MessagingMessage
import com.cirava.app.features.messaging.MessagingSettingsScreen
import com.cirava.app.features.messaging.NewConversationScreen
import com.cirava.app.domain.messaging.ConversationId
import com.cirava.app.features.notifications.InAppNotificationBanners
import com.cirava.app.features.notifications.NotificationSettingsScreen
import com.cirava.app.features.notifications.NotificationsHost
import com.cirava.app.features.onboarding.OnboardingScreen
import com.cirava.app.features.place.CreatePlaceScreen
import com.cirava.app.features.place.PlaceDetailScreen
import com.cirava.app.features.place.PlaceMessage
import com.cirava.app.features.place.PlacesHost
import com.cirava.app.features.place.PlacesListScreen
import com.cirava.app.features.safety.SafetyAlertScreen
import com.cirava.app.features.safety.SafetyCopy
import com.cirava.app.features.safety.SafetyHomeScreen
import com.cirava.app.features.safety.SafetyHost
import com.cirava.app.features.safety.SafetyMessage
import com.cirava.app.features.safety.SafetyOverviewState
import com.cirava.app.features.safety.SafetySettingsScreen
import com.cirava.app.features.safety.StartCheckInScreen
import java.time.Instant

/**
 * The app's navigation graph. Three nested graphs — onboarding, auth, main — and one
 * rule: the graph a user is in always matches their [SessionState]. When the state
 * changes underneath them (sign-out, expiry) the graph follows, with the back stack
 * cleared so nothing from the previous standing is reachable by pressing back.
 *
 * Takes state, callbacks and hosts ([CirclesHost], [LocationHost], [MapHost], [PlacesHost],
 * [NotificationsHost], [SafetyHost], [DrivingHost]) rather than ViewModels so it can be
 * composed in a test with no DI at all.
 */
@Composable
fun CiravaNavHost(
    startGraph: String,
    sessionState: SessionState,
    attemptState: AuthAttemptState,
    circles: CirclesHost,
    location: LocationHost,
    map: MapHost,
    places: PlacesHost,
    notifications: NotificationsHost,
    safety: SafetyHost,
    driving: DrivingHost,
    messaging: MessagingHost,
    account: AccountHost,
    onOnboardingFinished: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
    /** The location cloud's sharing card (docs/adr/0038); absent on builds and tests without a backend. */
    cloudSharing: com.cirava.app.features.location.CloudSharingHost? = null,
    /** Place search (Phase 13). Null on a stack without it; the search route and its entry points then do not exist. */
    placeSearch: com.cirava.app.features.place.search.PlaceSearchHost? = null,
    /** Trips and turn-by-turn (Phase 14). Null on a stack without them; the route and its entry points then do not exist. */
    trip: com.cirava.app.features.navigation.TripHost? = null,
    /** The family planner (Phase 15). Null on a stack without it; its routes then do not exist. */
    planner: com.cirava.app.features.planner.PlannerHost? = null,
    /** Automation (Phase 17, docs/adr/0046). Null on a stack without it, for the same reason. */
    automation: com.cirava.app.features.automation.AutomationHost? = null,
    /** Null in tests that do not exercise emergency contacts; the settings screen then offers no entry. */
    emergencyContacts: com.cirava.app.features.safety.EmergencyContactsViewModel? = null,
    /** The assistant (docs/adr/0049). Null in tests that do not exercise it; the circle screen then offers no entry. */
    assistant: com.cirava.app.features.assistant.AssistantViewModel? = null,
    /** Calls (docs/adr/0050). Null in tests that do not exercise them; no screen then offers a call. */
    calls: com.cirava.app.features.calls.CallViewModel? = null,
    /** Privacy & data (docs/adr/0051). Null in tests that do not exercise it; the account screen then offers no entry. */
    privacy: com.cirava.app.features.privacy.PrivacyViewModel? = null,
    /** Membership (docs/adr/0052). Null in tests that do not exercise it; the You hub then offers no entry. */
    membership: com.cirava.app.features.membership.MembershipViewModel? = null,
    /** Display names (docs/adr/0053). Null in tests that do not exercise them: people keep short ids. */
    people: com.cirava.app.features.you.PeopleViewModel? = null,
    auth: AuthActions = AuthActions(),
    codeFailure: AuthFailure? = null,
    navController: NavHostController = rememberNavController(),
    pendingTarget: NotificationTarget? = null,
    onTargetConsumed: () -> Unit = {},
    /** An invitation link the app was opened with; consumed when the join screen shows it. */
    pendingJoinLink: String? = null,
    onJoinLinkConsumed: () -> Unit = {},
    /** Hands an invitation link to the system share sheet. */
    onShareLink: (String) -> Unit = {}
) {
    // A call that starts or rings takes the screen, wherever the person was (docs/adr/0050).
    if (calls != null) {
        val callState by calls.state.collectAsStateWithLifecycle()
        val showsCall = callState.phase.let {
            it is com.cirava.app.domain.calls.CallPhase.Preparing || it is com.cirava.app.domain.calls.CallPhase.Calling ||
                it is com.cirava.app.domain.calls.CallPhase.Incoming
        }
        LaunchedEffect(showsCall) {
            if (showsCall) navController.awaitGraph()
            if (showsCall && navController.currentDestination?.route != CiravaDestinations.Main.CALL) {
                navController.navigate(CiravaDestinations.Main.CALL) { launchSingleTop = true }
            }
        }
    }
    LaunchedEffect(sessionState) {
        navController.awaitGraph()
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

    // Terms of use (2026-11-29): asked once per launch while the current terms are not accepted, never over a call or
    // a join link; "Not now" keeps everything working. No server (tests, a local build): never asked.
    val termsDirectory = if (people != null) com.cirava.app.features.trust.rememberTermsDirectory() else null
    val termsStatus = termsDirectory?.status?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(termsStatus, sessionState) {
        val terms = termsDirectory ?: return@LaunchedEffect
        if (sessionState !is SessionState.Authenticated || !terms.shouldAsk || pendingJoinLink != null) return@LaunchedEffect
        navController.currentBackStackEntryFlow.first { it.destination.parent?.route == CiravaDestinations.Main.GRAPH }
        val here = navController.currentDestination?.route
        if (here == CiravaDestinations.Main.CALL || here == CiravaDestinations.Main.JOIN_CIRCLE || here == CiravaDestinations.Main.TERMS) return@LaunchedEffect
        terms.markAsked()
        navController.navigate(CiravaDestinations.Main.TERMS) { launchSingleTop = true }
    }

    // An invitation link the app was opened with goes to the join screen wherever the app opened.
    // It used to be acted on only by the Circles tab, and the app opens on the Map: somebody who
    // tapped "join my circle" landed on a map and nothing happened until they found the right tab.
    LaunchedEffect(pendingJoinLink, sessionState) {
        if (pendingJoinLink == null || sessionState !is SessionState.Authenticated) return@LaunchedEffect
        navController.currentBackStackEntryFlow.first { it.destination.parent?.route == CiravaDestinations.Main.GRAPH }
        if (navController.currentDestination?.route != CiravaDestinations.Main.JOIN_CIRCLE) {
            navController.navigate(CiravaDestinations.Main.JOIN_CIRCLE) { launchSingleTop = true }
        }
    }

    val snackbar = remember { SnackbarHostState() }
    val context = androidx.compose.ui.platform.LocalContext.current
    val message by circles.message.collectAsStateWithLifecycle()
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        snackbar.showSnackbar(
            when (m) {
                is CirclesMessage.Success -> m.text
                is CirclesMessage.Invalid -> m.text
                is CirclesMessage.Failure -> CircleCopy.error(m.error)
            }.resolve(context)
        )
        circles.clearMessage()
    }
    val placeMessage by places.message.collectAsStateWithLifecycle()
    LaunchedEffect(placeMessage) {
        val m = placeMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is PlaceMessage.Success -> m.text; is PlaceMessage.Failure -> m.text }.resolve(context))
        places.clearMessage()
    }
    val searchState = placeSearch?.state?.collectAsStateWithLifecycle()
    LaunchedEffect(searchState?.value?.message) {
        val m = searchState?.value?.message ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is PlaceMessage.Success -> m.text; is PlaceMessage.Failure -> m.text }.resolve(context))
        placeSearch.clearMessage()
    }
    // Search is offered only where it can answer: a host exists and the build has a provider.
    val searchAvailable = searchState?.value?.available == true
    val openSearch: (() -> Unit)? = if (searchAvailable) ({ navController.navigate(CiravaDestinations.Main.PLACE_SEARCH) }) else null
    val safetyMessage by safety.message.collectAsStateWithLifecycle()
    LaunchedEffect(safetyMessage) {
        val m = safetyMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is SafetyMessage.Success -> m.text; is SafetyMessage.Failure -> m.text }.resolve(context))
        safety.clearMessage()
    }
    val drivingMessage by driving.message.collectAsStateWithLifecycle()
    LaunchedEffect(drivingMessage) {
        val m = drivingMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is DrivingMessage.Success -> m.text; is DrivingMessage.Failure -> m.text }.resolve(context))
        driving.clearMessage()
    }
    // Every automation result — saved, refused, could not be reached — was set and shown nowhere (2026-11-24).
    if (automation != null) {
        val automationMessage by automation.message.collectAsStateWithLifecycle()
        LaunchedEffect(automationMessage) {
            val m = automationMessage ?: return@LaunchedEffect
            if (m is com.cirava.app.features.automation.AutomationMessage.Pending) return@LaunchedEffect // the builder's own button says so
            snackbar.showSnackbar(when (m) {
                is com.cirava.app.features.automation.AutomationMessage.Info -> m.text
                is com.cirava.app.features.automation.AutomationMessage.Problem -> m.text
                is com.cirava.app.features.automation.AutomationMessage.Pending -> m.text
            }.resolve(context))
            automation.consumeMessage()
        }
    }
    val messagingMessage by messaging.message.collectAsStateWithLifecycle()
    LaunchedEffect(messagingMessage) {
        val m = messagingMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(when (m) { is MessagingMessage.Success -> m.text; is MessagingMessage.Failure -> m.text }.resolve(context))
        messaging.clearMessage()
    }

    // A tapped notification or in-app banner: re-authorize *now*, then route or say why not
    // (docs/adr/0018). Signed out drops the target: the auth graph is the only honest place.
    var tapped by remember { mutableStateOf<NotificationTarget?>(null) }
    val target = pendingTarget ?: tapped
    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        navController.awaitGraph()
        when (val resolution = notifications.resolve(t)) {
            is TargetResolution.Navigate -> {
                // Announcements belong to one circle: show that circle's, not whichever was last chosen.
                (resolution.target as? NotificationTarget.OpenAnnouncements)?.let { planner?.selectCircle(it.circleId) }
                // A target whose screen this build does not have (no planner, no backend) is
                // unavailable rather than a crash: navigate() throws for a route the graph lacks.
                val route = routeFor(resolution.target)
                val routed = runCatching { navController.navigate(route) { launchSingleTop = true } }.isSuccess
                if (!routed) navController.navigate(CiravaDestinations.Main.UNAVAILABLE) { launchSingleTop = true }
            }
            TargetResolution.Unavailable -> navController.navigate(CiravaDestinations.Main.UNAVAILABLE) { launchSingleTop = true }
            TargetResolution.RequiresSignIn -> Unit
        }
        tapped = null
        if (pendingTarget != null) onTargetConsumed()
    }
    val inApp by notifications.inApp.collectAsStateWithLifecycle()
    val safetyOverview by safety.overview.collectAsStateWithLifecycle()
    val drivingOverview by driving.overview.collectAsStateWithLifecycle()
    val conversationsOverview by messaging.conversations.collectAsStateWithLifecycle()
    // The names this person gave others; the map shows people by them (Cirava has no global names).
    if (people != null) {
        val peopleMessage by people.message.collectAsStateWithLifecycle()
        LaunchedEffect(peopleMessage) {
            val m = peopleMessage ?: return@LaunchedEffect
            snackbar.showSnackbar(m.resolve(context))
            people.consumeMessage()
        }
    }
    val membershipBadge = membership?.state?.collectAsStateWithLifecycle()?.value?.let { s ->
        (s as? com.cirava.app.features.membership.MembershipState.Content)?.entitlements?.let { e ->
            when {
                !e.enforced -> null
                e.plan == com.cirava.contract.v1.BillingPlans.PLUS -> stringResource(R.string.cirava_nav_host_plus)
                else -> stringResource(R.string.cirava_nav_host_free)
            }
        }
    }
    val personNames = (conversationsOverview as? ConversationsState.Content)?.view?.labels.orEmpty().mapValues { it.value.label }
    // A tab keeps its own back stack: leaving and returning restores where the person was.
    val selectTab: (CiravaTab) -> Unit = { tab ->
        navController.navigate(tab.route) {
            popUpTo(CiravaDestinations.Main.MAP) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    /**
     * Back to a tab's home from a screen that may have been opened from somewhere else (2026-11-23).
     *
     * Pops back to [tab]'s route when it is underneath; otherwise leaves the current screen and switches
     * to the tab. The old pattern — pop, and navigate to the tab's route if that failed — put the tab's
     * home *on top of* the screen it came from, so its back arrow led round in a circle, and a check-in
     * started from the map popped to nothing and stayed on the finished form.
     */
    val backToTab: (CiravaTab) -> Unit = { tab ->
        if (!navController.popBackStack(tab.route, inclusive = false)) {
            navController.popBackStack()
            selectTab(tab)
        }
    }

    val openDirections = rememberOpenDirections()

    val backEntry by navController.currentBackStackEntryAsState()
    val currentTab = CiravaTab.of(backEntry?.destination?.route)
    val unread = (conversationsOverview as? ConversationsState.Content)?.view?.unreadTotal ?: 0
    val safetyAttention = (safetyOverview as? SafetyOverviewState.Content)
        ?.let { it.myOpenAlerts.isNotEmpty() || it.audienceOpenAlerts.isNotEmpty() } == true
    androidx.compose.material3.Scaffold(
        modifier = modifier,
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        bottomBar = {
            if (currentTab != null && sessionState is SessionState.Authenticated) {
                CiravaBottomBar(current = currentTab, onSelect = selectTab, unread = unread, safetyAttention = safetyAttention)
            }
        }
    ) { shellPadding ->
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(shellPadding)
            .consumeWindowInsets(shellPadding)
    ) {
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
                        codeFailure = codeFailure,
                        onRequestCode = auth.onRequestCode,
                        onVerifyCode = auth.onVerifyCode,
                        onUsePasskey = auth.onUsePasskey,
                        onCancel = auth.onCancel
                    )
                }
            }

            navigation(
                route = CiravaDestinations.Main.GRAPH,
                startDestination = CiravaDestinations.Main.MAP
            ) {
                composable(CiravaDestinations.Main.CIRCLES) {
                    val overview by circles.overview.collectAsStateWithLifecycle()
                    val sync by circles.syncState.collectAsStateWithLifecycle()
                    CirclesOverviewScreen(
                        state = overview,
                        now = circles.now(),
                        syncStatus = CircleCopy.syncStatus(sync, circles.now(), onRetry = circles::refresh),
                        onJoin = if (sync is CircleSyncState.LocalOnly) null else ({ navController.navigate(CiravaDestinations.Main.JOIN_CIRCLE) }),
                        onCreate = { navController.navigate(CiravaDestinations.Main.CREATE_CIRCLE) },
                        onOpen = { id -> navController.navigate(CiravaDestinations.Main.circleDetail(id.value)) },
                        onOpenSafety = { selectTab(CiravaTab.Safety) },
                        safetyStatus = safetyStatusLine(safetyOverview, circles.now())?.resolve(),
                        onOpenDriving = { navController.navigate(CiravaDestinations.Main.DRIVING) },
                        drivingStatus = drivingStatusLine(drivingOverview)?.resolve(),
                        plan = planner?.let {
                            com.cirava.app.features.circles.PlanShortcuts(
                                today = { navController.navigate(CiravaDestinations.Main.PLANNER) },
                                calendar = { navController.navigate(CiravaDestinations.Main.PLANNER_CALENDAR) },
                                tasks = { navController.navigate(CiravaDestinations.Main.PLANNER_TASKS) },
                                shopping = { navController.navigate(CiravaDestinations.Main.PLANNER_SHOPPING) },
                                birthdays = { navController.navigate(CiravaDestinations.Main.PLANNER_BIRTHDAYS) },
                                announcements = { navController.navigate(CiravaDestinations.Main.PLANNER_ANNOUNCEMENTS) }
                            )
                        }
                    )
                }

                composable(CiravaDestinations.Main.JOIN_CIRCLE) {
                    val sync by circles.syncState.collectAsStateWithLifecycle()
                    val created by circles.created.collectAsStateWithLifecycle()
                    LaunchedEffect(created) {
                        val id = created ?: return@LaunchedEffect
                        circles.consumeCreated()
                        // Straight to "Let your people know where you are" (2026-11-28), when sharing exists on this build.
                        navController.navigate(if (cloudSharing != null) CiravaDestinations.Main.shareSetup(id.value) else CiravaDestinations.Main.circleDetail(id.value)) {
                            popUpTo(CiravaDestinations.Main.JOIN_CIRCLE) { inclusive = true }
                        }
                    }
                    com.cirava.app.features.circles.JoinCircleFromLink(
                        pendingLink = pendingJoinLink,
                        onLinkConsumed = onJoinLinkConsumed,
                        canJoin = sync !is CircleSyncState.LocalOnly,
                        onJoin = circles::join,
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(CiravaDestinations.Main.CREATE_CIRCLE) {
                    val created by circles.created.collectAsStateWithLifecycle()
                    LaunchedEffect(created) {
                        val id = created ?: return@LaunchedEffect
                        circles.consumeCreated()
                        navController.navigate(if (cloudSharing != null) CiravaDestinations.Main.shareSetup(id.value) else CiravaDestinations.Main.circleDetail(id.value)) {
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
                        onRename = { circles.rename(id, it) },
                        onRemove = { target -> circles.remove(id, target) },
                        onConfirm = { target -> circles.confirm(id, target) },
                        onChangeRole = { target, role -> circles.changeRole(id, target, role) },
                        onTransferOwnership = { target -> circles.transferOwnership(id, target) },
                        onAskAssistant = assistant?.let { { navController.navigate(CiravaDestinations.Main.circleAssistant(id.value)) } }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.CIRCLE_INVITE,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CIRCLE_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = CircleId(entry.arguments!!.getString(CiravaDestinations.Main.CIRCLE_ID_ARG)!!)
                    LaunchedEffect(id) { circles.select(id) }
                    val detail by circles.detail.collectAsStateWithLifecycle()
                    val sync by circles.syncState.collectAsStateWithLifecycle()
                    InviteMemberScreen(
                        state = detail,
                        now = circles.now(),
                        onBack = { navController.popBackStack() },
                        onCreateLink = { circles.createInvitationLink(id) },
                        onRevoke = circles::revokeInvitation,
                        linksShareable = sync !is CircleSyncState.LocalOnly,
                        onShare = onShareLink
                    )
                }

                if (cloudSharing != null) composable(
                    route = CiravaDestinations.Main.SHARE_SETUP,
                    arguments = listOf(androidx.navigation.navArgument(CiravaDestinations.Main.SHARE_SETUP_CIRCLE_ARG) { type = androidx.navigation.NavType.StringType; nullable = true; defaultValue = null })
                ) { entry ->
                    com.cirava.app.features.location.ShareSetupScreen(
                        host = cloudSharing,
                        circleId = entry.arguments?.getString(CiravaDestinations.Main.SHARE_SETUP_CIRCLE_ARG),
                        onDone = { navController.popBackStack(); selectTab(CiravaTab.Map) },
                        onInvite = { id -> navController.navigate(CiravaDestinations.Main.circleInvite(id)) }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.PERSON,
                    arguments = listOf(androidx.navigation.navArgument(CiravaDestinations.Main.PERSON_ARG) { type = androidx.navigation.NavType.StringType })
                ) { entry ->
                    val account = com.cirava.app.domain.identity.AccountId(java.net.URLDecoder.decode(entry.arguments?.getString(CiravaDestinations.Main.PERSON_ARG).orEmpty(), "UTF-8"))
                    // Message and Call go through the direct conversation with this person, created if it does not exist yet.
                    var callWhenOpened by remember { mutableStateOf(false) }
                    val callScope = androidx.compose.runtime.rememberCoroutineScope()
                    val placeCall = com.cirava.app.features.calls.rememberCallPlacer(calls, onPlaced = {}, onDenied = { why -> callScope.launch { snackbar.showSnackbar(why) } })
                    val opened by messaging.opened.collectAsStateWithLifecycle()
                    LaunchedEffect(opened) {
                        val id = opened ?: return@LaunchedEffect
                        messaging.consumeOpened()
                        if (callWhenOpened && placeCall != null) { callWhenOpened = false; placeCall(id.value, false) }
                        else navController.navigate(CiravaDestinations.Main.conversation(id.value))
                    }
                    com.cirava.app.features.map.PersonScreen(
                        account = account,
                        map = map,
                        sharing = cloudSharing,
                        names = personNames,
                        onBack = { navController.popBackStack() },
                        onMessage = { messaging.startDirect(it) },
                        onCall = placeCall?.let { { a -> callWhenOpened = true; messaging.startDirect(a) } },
                        onNotifications = { navController.navigate(CiravaDestinations.Main.NOTIFICATIONS) }
                    )
                }

                composable(CiravaDestinations.Main.LOCATION) {
                    LocationScreen(host = location, onBack = { navController.popBackStack() }, cloud = cloudSharing)
                }

                composable(CiravaDestinations.Main.MAP) {
                    val event by map.event.collectAsStateWithLifecycle()
                    // A map that was not opened by a place's "Move on map" is not moving anything. The
                    // move target used to outlive backing out of that flow, so the next long press
                    // anywhere silently moved the place and popped the Map tab's own root.
                    val openedForMove = navController.previousBackStackEntry?.destination?.route == CiravaDestinations.Main.PLACE_DETAIL
                    LaunchedEffect(openedForMove) { if (!openedForMove) map.cancelPick() }
                    LaunchedEffect(event) {
                        when (val e = event ?: return@LaunchedEffect) {
                            is MapEvent.CreatePlaceAt -> {
                                // While a gathering is being given a venue, a long press is that venue
                                // rather than a new saved place. Decided here because the map has no
                                // reason to know the planner exists, and because the two outcomes are
                                // genuinely different things to do with the same gesture (docs/adr/0046).
                                val draft = planner?.gatheringDraft?.value
                                // Both must hold: the draft is waiting for a point, and this map was
                                // opened by the venue picker. A draft left waiting (the person backed
                                // out of the map) used to turn a later, unrelated long press into a
                                // venue and pop the Map tab's own root off the stack.
                                val openedForVenue = navController.previousBackStackEntry?.destination?.route == CiravaDestinations.Main.GATHERING_VENUE
                                if (planner != null && draft?.pickingOnMap == true && openedForVenue) {
                                    planner.venuePointPicked(e.coordinate)
                                    navController.popBackStack()
                                } else {
                                    navController.navigate(
                                        CiravaDestinations.Main.placeNew(e.coordinate.latitude, e.coordinate.longitude)
                                    )
                                }
                            }
                            is MapEvent.PlaceMoved -> if (openedForMove) navController.popBackStack()
                            is MapEvent.Failed -> snackbar.showSnackbar(e.text.resolve(context))
                        }
                        map.consumeEvent()
                    }
                    MapScreen(
                        map = map,
                        trip = trip,
                        onOpenNavigation = { navController.navigate(CiravaDestinations.Main.NAVIGATION) },
                        location = location,
                        onOpenCircles = { selectTab(CiravaTab.Circles) },
                        onOpenPlaces = { navController.navigate(CiravaDestinations.Main.PLACES) },
                        onOpenSearch = openSearch,
                        names = personNames,
                        onCheckIn = { navController.navigate(CiravaDestinations.Main.SAFETY_NEW) },
                        onOpenSafety = { selectTab(CiravaTab.Safety) },
                        sharing = cloudSharing,
                        onOpenShareSetup = if (cloudSharing != null) { { navController.navigate(CiravaDestinations.Main.shareSetup()) } } else null,
                        onOpenPerson = { a -> navController.navigate(CiravaDestinations.Main.person(a.value)) }
                    )
                }

                composable(CiravaDestinations.Main.PLACES) {
                    val list by places.list.collectAsStateWithLifecycle()
                    PlacesListScreen(
                        state = list,
                        onBack = { navController.popBackStack() },
                        onOpen = { id -> navController.navigate(CiravaDestinations.Main.placeDetail(id.value)) },
                        onOpenMap = { selectTab(CiravaTab.Map) },
                        onSearch = openSearch,
                        onReset = places::resetStore
                    )
                }

                if (trip != null) {
                    composable(CiravaDestinations.Main.NAVIGATION) {
                        com.cirava.app.features.navigation.NavigationScreen(
                            host = trip,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }

                if (planner != null) {
                    composable(CiravaDestinations.Main.PLANNER) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_today),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage,
                            onRetry = planner::refresh
                        ) { frame ->
                            com.cirava.app.features.planner.TodayScreen(
                                modifier = frame,
                                ui = ui,
                                readerZone = java.time.ZoneId.systemDefault(),
                                onOpenGathering = { navController.navigate(CiravaDestinations.Main.gathering(it)) },
                                onToggleTask = { planner.setTaskCompleted(it.id, it.state != com.cirava.app.domain.planner.TaskState.Completed) },
                                onOpenCalendar = { navController.navigate(CiravaDestinations.Main.PLANNER_CALENDAR) },
                                onOpenShopping = { navController.navigate(CiravaDestinations.Main.PLANNER_SHOPPING) },
                                onOpenAnnouncements = { navController.navigate(CiravaDestinations.Main.PLANNER_ANNOUNCEMENTS) }
                            )
                        }
                    }
                    composable(CiravaDestinations.Main.PLANNER_CALENDAR) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_calendar),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage
                        ) { frame ->
                            com.cirava.app.features.planner.CalendarScreen(
                                modifier = frame,
                                ui = ui,
                                readerZone = java.time.ZoneId.systemDefault(),
                                onMonth = { planner.showMonth(it) },
                                onOpenGathering = { navController.navigate(CiravaDestinations.Main.gathering(it)) },
                                onNewGathering = {
                                    planner.startGatheringDraft()
                                    navController.navigate(CiravaDestinations.Main.GATHERING_NEW)
                                }
                            )
                        }
                    }

                    composable(CiravaDestinations.Main.GATHERING_NEW) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        val draft = planner.gatheringDraft.collectAsStateWithLifecycle().value
                        // Saving: the form waits for the server, and closes only once the gathering exists.
                        var saving by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { planner.clearMessage() }
                        com.cirava.app.features.planner.CreateGatheringScreen(
                            circleName = ui.circles.firstOrNull { it.circleId == ui.selected }?.name,
                            venue = draft.venue,
                            // The circle's other active members, by the name this reader knows them by
                            // (ADR 0053): a nickname, their chosen name, or a short code — never an email.
                            // Editing offers only the people not already asked.
                            invitable = ui.members
                                .filter { m -> draft.editing == null || ui.openAttendees.none { it.accountId == m } && ui.open?.gathering?.host != m }
                                .map { it.value to com.cirava.app.domain.identity.PersonNames.of(it) },
                            busy = ui.loading || saving,
                            problem = if (saving) null else ui.message?.resolve(),
                            onPickVenue = { navController.navigate(CiravaDestinations.Main.GATHERING_VENUE) },
                            onClearVenue = planner::clearVenue,
                            draft = draft,
                            onDraftChange = planner::editGatheringDraft,
                            onCreate = { title, start, end, allDay, invite ->
                                // It used to clear the form and close before the server answered, so a
                                // refused or offline create lost everything that had been typed.
                                saving = true
                                if (draft.editing != null) planner.updateGathering(title, start, end, allDay, draft.venue, invite) { saved ->
                                    saving = false
                                    if (saved) { planner.cancelGatheringDraft(); navController.popBackStack() }
                                } else planner.createGathering(title, start, end, allDay, draft.venue, invite) { created ->
                                    saving = false
                                    if (created) {
                                        planner.cancelGatheringDraft()
                                        // Back on the calendar at the day it was planned for, so it is
                                        // seen where it was put — next month's dinner used to be out of view.
                                        planner.focusOn(start.atZone(java.time.ZoneId.systemDefault()).toLocalDate())
                                        navController.popBackStack()
                                    }
                                }
                            },
                            onCancel = { planner.cancelGatheringDraft(); navController.popBackStack() }
                        )
                    }

                    composable(CiravaDestinations.Main.GATHERING_VENUE) {
                        val draft = planner.gatheringDraft.collectAsStateWithLifecycle().value
                        // Back on the picker means the map is no longer answering it, point or not.
                        LaunchedEffect(Unit) { planner.stopPickingOnMap() }
                        val saved = places.list.collectAsStateWithLifecycle().value.places
                        com.cirava.app.features.planner.VenuePickerScreen(
                            search = placeSearch,
                            savedPlaces = saved,
                            pickedPoint = draft.pickedPoint,
                            onPickOnMap = {
                                planner.beginPickingVenueOnMap()
                                navController.navigate(CiravaDestinations.Main.MAP)
                            },
                            onChosen = { venue -> planner.chooseVenue(venue); navController.popBackStack() },
                            onCancel = { navController.popBackStack() }
                        )
                    }

                    composable(CiravaDestinations.Main.PLANNER_TASKS) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_tasks),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage
                        ) { frame ->
                            com.cirava.app.features.planner.TasksScreen(
                                modifier = frame,
                                ui = ui,
                                now = java.time.Instant.now(),
                                readerZone = java.time.ZoneId.systemDefault(),
                                onCreate = { title -> planner.createTask(title, null) },
                                onCreateFor = { title, assignment -> planner.createTask(title, null, assignment) },
                                onAssign = planner::assignTask,
                                onToggle = { planner.setTaskCompleted(it.id, it.state != com.cirava.app.domain.planner.TaskState.Completed) },
                                onDelete = { planner.deleteTask(it) }
                            )
                        }
                    }
                    composable(CiravaDestinations.Main.PLANNER_SHOPPING) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_shopping),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage
                        ) { frame ->
                            com.cirava.app.features.planner.ShoppingScreen(
                                modifier = frame,
                                ui = ui,
                                onCreateList = { planner.createShoppingList(it) },
                                onAddItem = { listId, name -> planner.addShoppingItem(listId, name, null) },
                                onToggleItem = { itemId, completed -> planner.setItemCompleted(itemId, completed) },
                                onRemoveItem = planner::removeShoppingItem,
                                onRenameList = planner::renameShoppingList,
                                onDeleteList = planner::deleteShoppingList
                            )
                        }
                    }
                    composable(CiravaDestinations.Main.PLANNER_BIRTHDAYS) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_birthdays),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage
                        ) { frame ->
                            com.cirava.app.features.planner.BirthdaysScreen(
                                modifier = frame,
                                ui = ui,
                                today = java.time.LocalDate.now(),
                                onAdd = { name, month, day, year -> planner.addBirthday(name, month, day, year) },
                                onRemove = planner::removeBirthday
                            )
                        }
                    }
                    composable(CiravaDestinations.Main.PLANNER_ANNOUNCEMENTS) {
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { planner.refresh() }
                        com.cirava.app.features.planner.PlannerFrame(
                            title = androidx.compose.ui.res.stringResource(com.cirava.app.R.string.planner_title_announcements),
                            ui = ui,
                            onBack = { navController.popBackStack() },
                            onSelectCircle = planner::selectCircle,
                            onDismissMessage = planner::clearMessage
                        ) { frame ->
                            com.cirava.app.features.planner.AnnouncementsScreen(
                                modifier = frame,
                                ui = ui,
                                now = java.time.Instant.now(),
                                readerZone = java.time.ZoneId.systemDefault(),
                                onPost = { body, expiresAt, settled -> planner.postAnnouncement(body, expiresAt, settled) },
                                onRemove = planner::removeAnnouncement
                            )
                        }
                    }
                    composable(
                        CiravaDestinations.Main.GATHERING,
                        arguments = listOf(navArgument(CiravaDestinations.Main.GATHERING_ID_ARG) { type = NavType.StringType })
                    ) { entry ->
                        val id = entry.arguments?.getString(CiravaDestinations.Main.GATHERING_ID_ARG).orEmpty()
                        val ui = planner.state.collectAsStateWithLifecycle().value
                        LaunchedEffect(id) {
                            planner.clearMessage()
                            if (id.isNotBlank()) planner.openGathering(com.cirava.app.domain.planner.GatheringId(id))
                        }
                        // Found on the phone (2026-11-24): the title sat under the clock, with no arrow back.
                        val leave = { planner.closeGathering(); navController.popBackStack(); Unit }
                        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().statusBarsPadding()) {
                        com.cirava.app.core.design.component.ScreenHeader(title = stringResource(R.string.planner_title_gathering), onBack = leave)
                        com.cirava.app.features.planner.GatheringDetailScreen(
                            modifier = Modifier.weight(1f),
                            view = ui.open,
                            attendees = ui.openAttendees,
                            readerZone = java.time.ZoneId.systemDefault(),
                            now = java.time.Instant.now(),
                            canEdit = ui.open != null && ui.me != null &&
                                (ui.open.gathering.host == ui.me || (ui.canManage && ui.open.gathering.circleId == ui.selected)),
                            onRespond = { answer, share ->
                                ui.open?.let { planner.respond(it.gathering.id, answer, share) }
                            },
                            // Event → place → navigation, and nothing more than a handoff
                            // (docs/adr/0044). The venue becomes the destination the trip flow
                            // already understands; the route, the alternatives, the start and
                            // the guidance are Phase 14's, untouched. The person still presses
                            // Start themselves on the map — the planner does not set anybody off.
                            //
                            // The gathering link only travels where the consent did: with the
                            // sharing switch off, this is an ordinary trip to a place, and
                            // nobody at the gathering is told anything about it.
                            // Directions to the venue from where the phone is, in its maps app. This
                            // used to plan through the server's Routes API (no key in production, so a
                            // 503 every time) and then show the map with nothing on it.
                            onNavigate = ui.open?.gathering?.takeIf { !it.isCancelled }?.venue?.let { venue ->
                                { openDirections(venue.coordinate, venue.label) }
                            },
                            onCancel = { ui.open?.let { planner.cancelGathering(it.gathering.id) } },
                            onBack = leave,
                            isHost = ui.open != null && ui.me != null && ui.open.gathering.host == ui.me,
                            me = ui.me,
                            onEdit = ui.open?.let { view ->
                                { planner.editGathering(view); navController.navigate(CiravaDestinations.Main.GATHERING_NEW) }
                            },
                            saving = ui.sync == com.cirava.app.features.planner.SyncState.Saving,
                            problem = ui.message?.resolve()
                        )
                        }
                    }
                }

                if (placeSearch != null) {
                    composable(CiravaDestinations.Main.PLACE_SEARCH) {
                        val created = searchState?.value?.created
                        LaunchedEffect(created) {
                            val id = created ?: return@LaunchedEffect
                            placeSearch.consumeCreated()
                            navController.navigate(CiravaDestinations.Main.placeDetail(id.value)) {
                                popUpTo(CiravaDestinations.Main.PLACE_SEARCH) { inclusive = true }
                            }
                        }
                        com.cirava.app.features.place.search.PlaceSearchScreen(
                            host = placeSearch,
                            onBack = { navController.popBackStack() },
                            onOpenMap = { selectTab(CiravaTab.Map) }
                        )
                    }
                }

                composable(
                    route = CiravaDestinations.Main.PLACE_NEW,
                    arguments = listOf(
                        navArgument(CiravaDestinations.Main.LAT_ARG) { type = NavType.StringType },
                        navArgument(CiravaDestinations.Main.LNG_ARG) { type = NavType.StringType }
                    )
                ) { entry ->
                    val coordinate = runCatching {
                        Coordinate(
                            entry.arguments!!.getString(CiravaDestinations.Main.LAT_ARG)!!.toDouble(),
                            entry.arguments!!.getString(CiravaDestinations.Main.LNG_ARG)!!.toDouble()
                        )
                    }.getOrNull()
                    val created by places.created.collectAsStateWithLifecycle()
                    LaunchedEffect(created) {
                        val id = created ?: return@LaunchedEffect
                        places.consumeCreated()
                        navController.navigate(CiravaDestinations.Main.placeDetail(id.value)) {
                            popUpTo(CiravaDestinations.Main.PLACE_NEW) { inclusive = true }
                        }
                    }
                    if (coordinate == null) {
                        LaunchedEffect(Unit) { navController.popBackStack() }
                    } else {
                        CreatePlaceScreen(
                            coordinate = coordinate,
                            onSave = { name, kind -> places.create(name, coordinate, kind) },
                            onCancel = { navController.popBackStack() }
                        )
                    }
                }

                composable(
                    route = CiravaDestinations.Main.PLACE_DETAIL,
                    arguments = listOf(navArgument(CiravaDestinations.Main.PLACE_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = PlaceId(entry.arguments!!.getString(CiravaDestinations.Main.PLACE_ID_ARG)!!)
                    LaunchedEffect(id) { places.select(id) }
                    // Back on the place means the map is no longer moving it, moved or not.
                    LaunchedEffect(Unit) { map.cancelPick() }
                    val detail by places.detail.collectAsStateWithLifecycle()
                    val placeAlerts by places.alerts.collectAsStateWithLifecycle()
                    PlaceDetailScreen(
                        place = detail,
                        alerts = placeAlerts,
                        onSetAlert = { circle, arrive, on, text -> places.setPlaceAlert(id, circle, arrive, on, text) },
                        onRetryAlerts = { places.reloadPlaceAlerts() },
                        onBack = { navController.popBackStack() },
                        onDirections = { p -> openDirections(p.coordinate, p.name) },
                        onRename = { name -> places.rename(id, name) },
                        onSetKind = { kind -> places.setKind(id, kind) },
                        onMove = {
                            detail?.let { map.beginMove(it.id, it.name) }
                            navController.navigate(CiravaDestinations.Main.MAP)
                        },
                        onDelete = { places.delete(id); navController.popBackStack() }
                    )
                }

                composable(CiravaDestinations.Main.SESSION) {
                    val session = (sessionState as? SessionState.Authenticated)?.session
                    if (session != null) {
                        LaunchedEffect(Unit) { account.load() }
                        val accountState by account.uiState.collectAsStateWithLifecycle()
                        val busy by account.isBusy.collectAsStateWithLifecycle()
                        val accountMessage by account.message.collectAsStateWithLifecycle()
                        val pushState by account.pushState.collectAsStateWithLifecycle()
                        LaunchedEffect(accountMessage) {
                            val m = accountMessage ?: return@LaunchedEffect
                            snackbar.showSnackbar(when (m) { is AccountMessage.Info -> m.text; is AccountMessage.Problem -> m.text }.resolve(context))
                            account.consumeMessage()
                        }
                        SessionScreen(
                            session = session,
                            state = accountState,
                            busy = busy,
                            onSignOut = onSignOut,
                            onRevokeSession = account::revokeSession,
                            onSignOutEverywhereElse = account::signOutEverywhereElse,
                            onAddPasskey = account::addPasskey,
                            onRemovePasskey = account::removePasskey,
                            onRemoveAllPasskeys = account::removeAllPasskeys,
                            onDeleteAccount = { account.deleteAccount { } },
                            onRetry = account::load,
                            onOpenNotifications = { navController.navigate(CiravaDestinations.Main.NOTIFICATIONS) },
                            pushState = pushState,
                            passkeyReadiness = account.passkeyReadiness.collectAsStateWithLifecycle().value,
                            onCheckPasskeySetup = account::checkPasskeySetup,
                            onOpenPrivacy = privacy?.let { { navController.navigate(CiravaDestinations.Main.PRIVACY) } }
                        )
                    }
                }

                composable(CiravaDestinations.Main.YOU) {
                    val session = (sessionState as? SessionState.Authenticated)?.session
                    LaunchedEffect(Unit) { account.load() }
                    val accountState by account.uiState.collectAsStateWithLifecycle()
                    com.cirava.app.features.you.YouScreen(
                        accountLine = (accountState as? AccountUiState.Content)?.account?.email,
                        accountKey = session?.accountId?.value ?: "me",
                        versionName = com.cirava.app.BuildConfig.VERSION_NAME,
                        drivingBadge = if ((drivingOverview as? DrivingOverviewState.Content)?.active != null) stringResource(R.string.cirava_nav_host_on) else null,
                        go = com.cirava.app.features.you.YouDestinations(
                            location = { navController.navigate(CiravaDestinations.Main.LOCATION) },
                            safetySettings = { navController.navigate(CiravaDestinations.Main.SAFETY_SETTINGS) },
                            notifications = { navController.navigate(CiravaDestinations.Main.NOTIFICATIONS) },
                            account = { navController.navigate(CiravaDestinations.Main.SESSION) },
                            driving = { navController.navigate(CiravaDestinations.Main.DRIVING) },
                            emergencyContacts = emergencyContacts?.let { { navController.navigate(CiravaDestinations.Main.EMERGENCY_CONTACTS) } },
                            automations = automation?.let { { navController.navigate(CiravaDestinations.Main.AUTOMATIONS) } },
                            privacy = privacy?.let { { navController.navigate(CiravaDestinations.Main.PRIVACY) } },
                            membership = membership?.let { { navController.navigate(CiravaDestinations.Main.MEMBERSHIP) } },
                            blocked = { navController.navigate(CiravaDestinations.Main.BLOCKED) }
                        ),
                        membershipBadge = membershipBadge,
                        displayName = people?.ownName?.collectAsStateWithLifecycle()?.value,
                        onSaveName = people?.takeIf { it.editable }?.let { vm -> { name: String? -> vm.setOwnName(name) } },
                        hasPhoto = people?.hasPhoto?.collectAsStateWithLifecycle()?.value == true,
                        onSavePhoto = people?.takeIf { it.editable }?.let { vm -> { jpeg: ByteArray? -> vm.setOwnPhoto(jpeg) } },
                        onRemovePhoto = people?.takeIf { it.editable }?.let { vm -> { vm.removeOwnPhoto() } },
                        onSignOut = onSignOut
                    )
                }

                composable(CiravaDestinations.Main.MEMBERSHIP) {
                    membership?.let { vm ->
                        LaunchedEffect(Unit) { vm.refresh() }
                        val membershipState by vm.state.collectAsStateWithLifecycle()
                        val membershipMessage by vm.message.collectAsStateWithLifecycle()
                        val overview by circles.overview.collectAsStateWithLifecycle()
                        val activity = androidx.activity.compose.LocalActivity.current
                        com.cirava.app.features.membership.MembershipScreen(
                            state = membershipState,
                            message = membershipMessage?.resolve(),
                            // A family plan may cover a circle this person owns and that is still going.
                            ownedCircles = (overview as? com.cirava.app.features.circles.CirclesOverviewState.Content)?.circles.orEmpty()
                                .filter { it.myRole == com.cirava.app.domain.circle.Role.Owner && it.lifecycle == com.cirava.app.domain.circle.CircleLifecycle.Active }
                                .map { com.cirava.app.features.membership.OwnedCircle(it.circle.id.value, it.circle.displayName) },
                            onBack = { navController.popBackStack() },
                            onRetry = vm::refresh,
                            onBuy = { offer, family -> activity?.let { a -> vm.buy({ a }, offer, family) } },
                            onSetFamilyCircle = vm::setFamilyCircle,
                            onConsumeMessage = vm::consumeMessage
                        )
                    }
                }

                composable(CiravaDestinations.Main.TERMS) {
                    com.cirava.app.features.trust.TermsScreen(onClose = { navController.popBackStack() })
                }

                composable(CiravaDestinations.Main.BLOCKED) {
                    com.cirava.app.features.trust.BlockedPeopleScreen(onBack = { navController.popBackStack() })
                }

                composable(CiravaDestinations.Main.PRIVACY) {
                    privacy?.let { vm ->
                        LaunchedEffect(Unit) { vm.refresh() }
                        val privacyState by vm.state.collectAsStateWithLifecycle()
                        val privacyMessage by vm.message.collectAsStateWithLifecycle()
                        com.cirava.app.features.privacy.PrivacyScreen(
                            state = privacyState,
                            message = privacyMessage?.resolve(),
                            onBack = { vm.consumeMessage(); navController.popBackStack() },
                            onRetry = vm::refresh,
                            onExport = vm::export,
                            onDeleteLocationData = vm::deleteLocationData,
                            terms = termsStatus?.let { s ->
                                if (s.upToDate) androidx.compose.ui.res.stringResource(com.cirava.app.R.string.privacy_terms_accepted, com.cirava.app.features.trust.termsAcceptedDate(s.acceptedAt) ?: s.currentVersion)
                                else androidx.compose.ui.res.stringResource(com.cirava.app.R.string.privacy_terms_pending)
                            },
                            onOpenTerms = { navController.navigate(CiravaDestinations.Main.TERMS) { launchSingleTop = true } }
                        )
                    }
                }

                composable(CiravaDestinations.Main.SAFETY) {
                    SafetyHomeScreen(
                        host = safety,
                        onBack = null,
                        onStartCheckIn = { navController.navigate(CiravaDestinations.Main.SAFETY_NEW) },
                        onOpenAlert = { id -> navController.navigate(CiravaDestinations.Main.safetyAlert(id.value)) },
                        onOpenSettings = { navController.navigate(CiravaDestinations.Main.SAFETY_SETTINGS) }
                    )
                }

                composable(CiravaDestinations.Main.SAFETY_NEW) {
                    StartCheckInScreen(
                        host = safety,
                        onStarted = { backToTab(CiravaTab.Safety) },
                        onCancel = { navController.popBackStack() }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.SAFETY_ALERT,
                    arguments = listOf(navArgument(CiravaDestinations.Main.ALERT_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = SafetyAlertId(entry.arguments!!.getString(CiravaDestinations.Main.ALERT_ID_ARG)!!)
                    SafetyAlertScreen(
                        host = safety,
                        alertId = id,
                        onBack = { backToTab(CiravaTab.Safety) },
                        onOpenMap = { selectTab(CiravaTab.Map) }
                    )
                }

                composable(CiravaDestinations.Main.DRIVING) {
                    DrivingHomeScreen(
                        host = driving,
                        location = location,
                        onBack = { navController.popBackStack() },
                        onOpenSettings = { navController.navigate(CiravaDestinations.Main.DRIVING_SETTINGS) },
                        onOpenSafety = { selectTab(CiravaTab.Safety) }
                    )
                }

                composable(CiravaDestinations.Main.DRIVING_SETTINGS) {
                    DrivingSettingsScreen(host = driving, onBack = { navController.popBackStack() })
                }

                // Automation (docs/adr/0046). Null on a stack without it, like the planner: the
                // routes then do not exist rather than existing and failing.
                if (automation != null) {
                    composable(CiravaDestinations.Main.AUTOMATIONS) {
                        val ui = automation.list.collectAsStateWithLifecycle().value
                        val working = automation.busy.collectAsStateWithLifecycle().value
                        LaunchedEffect(Unit) { automation.refresh() }
                        com.cirava.app.features.automation.AutomationsScreen(
                            state = ui,
                            busy = working,
                            onBack = { navController.popBackStack() },
                            onNew = { automation.startNew(); navController.navigate(CiravaDestinations.Main.AUTOMATION_NEW) },
                            onOpen = { id -> automation.openHistory(id); navController.navigate(CiravaDestinations.Main.automationHistory(id)) },
                            onSetEnabled = automation::setEnabled,
                            onDelete = automation::delete,
                            onRetry = automation::refresh
                        )
                    }

                    composable(CiravaDestinations.Main.AUTOMATION_NEW) {
                        val draft = automation.builder.collectAsStateWithLifecycle().value
                        val ui = automation.list.collectAsStateWithLifecycle().value
                        val working = automation.busy.collectAsStateWithLifecycle().value
                        // The builder closes itself once the draft is cleared, which the view model
                        // does only on a confirmed save — so a failed save keeps the person's work.
                        LaunchedEffect(draft.trigger, draft.action, draft.editing) {
                            if (draft.trigger == null && draft.action == null && draft.editing == null && !draft.saving) Unit
                        }
                        com.cirava.app.features.automation.AutomationBuilderScreen(
                            state = draft,
                            circles = (ui as? com.cirava.app.features.automation.AutomationListState.Content)?.circles ?: emptyList(),
                            // The places this phone holds, so "when I get to …" can name one. The
                            // coordinate never leaves the device: a place rule travels as an id
                            // (docs/adr/0046). An empty list simply offers no place chips, which is
                            // the honest state for somebody who has saved none.
                            places = places.list.collectAsStateWithLifecycle().value.places,
                            busy = working,
                            onChooseCircle = automation::chooseCircle,
                            onChooseTrigger = automation::chooseTrigger,
                            onAddCondition = automation::addCondition,
                            onRemoveCondition = automation::removeCondition,
                            onChooseAction = automation::chooseAction,
                            // Closes once the server has the rule. It used to close at once, so a rule refused
                            // or never sent looked saved.
                            onSave = { automation.save { saved -> if (saved) navController.popBackStack() } },
                            onCancel = { automation.cancelBuilding(); navController.popBackStack() }
                        )
                    }

                    composable(CiravaDestinations.Main.AUTOMATION_HISTORY) {
                        val ui = automation.history.collectAsStateWithLifecycle().value
                        com.cirava.app.features.automation.AutomationHistoryScreen(
                            state = ui,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }

                composable(CiravaDestinations.Main.CONVERSATIONS) {
                    ConversationsScreen(
                        host = messaging,
                        onBack = null,
                        onOpen = { id -> navController.navigate(CiravaDestinations.Main.conversation(id.value)) },
                        onNew = { navController.navigate(CiravaDestinations.Main.CONVERSATION_NEW) },
                        onOpenSettings = { navController.navigate(CiravaDestinations.Main.MESSAGING_SETTINGS) }
                    )
                }

                composable(CiravaDestinations.Main.CONVERSATION_NEW) {
                    NewConversationScreen(
                        host = messaging,
                        onBack = { navController.popBackStack() },
                        onOpened = { id ->
                            navController.navigate(CiravaDestinations.Main.conversation(id.value)) {
                                popUpTo(CiravaDestinations.Main.CONVERSATION_NEW) { inclusive = true }
                            }
                        }
                    )
                }

                composable(CiravaDestinations.Main.MESSAGING_SETTINGS) {
                    MessagingSettingsScreen(host = messaging, onBack = { navController.popBackStack() }, onOpenNotifications = { navController.navigate(CiravaDestinations.Main.NOTIFICATIONS) })
                }

                composable(
                    route = CiravaDestinations.Main.CONVERSATION_DETAIL,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CONVERSATION_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = ConversationId(entry.arguments!!.getString(CiravaDestinations.Main.CONVERSATION_ID_ARG)!!)
                    // A refused microphone used to end here in silence: the call simply did not start.
                    val callScope = androidx.compose.runtime.rememberCoroutineScope()
                    val placeCall = com.cirava.app.features.calls.rememberCallPlacer(
                        calls, onPlaced = {},
                        onDenied = { why -> callScope.launch { snackbar.showSnackbar(why) } }
                    )
                    ConversationDetailScreen(
                        host = messaging,
                        conversationId = id,
                        onBack = { backToTab(CiravaTab.Messages) },
                        onOpenSettings = { navController.navigate(CiravaDestinations.Main.conversationSettings(id.value)) },
                        onCall = placeCall?.let { place -> { video -> place(id.value, video) } }
                    )
                }

                composable(CiravaDestinations.Main.CALL) {
                    calls?.let { vm ->
                        val callState by vm.state.collectAsStateWithLifecycle()
                        val names by vm.names.collectAsStateWithLifecycle()
                        val media by vm.currentMedia.collectAsStateWithLifecycle()
                        // Nothing to show once the call is dismissed: leave rather than draw an empty call.
                        LaunchedEffect(callState.phase) {
                            if (callState.phase is com.cirava.app.domain.calls.CallPhase.Idle) navController.popBackStack()
                        }
                        com.cirava.app.features.calls.CallScreen(
                            state = callState,
                            me = vm.me,
                            names = names,
                            media = media,
                            onAccept = vm::accept,
                            onDecline = vm::decline,
                            onHangUp = vm::hangUp,
                            onMute = vm::toggleMute,
                            onSpeaker = vm::toggleSpeaker,
                            onCamera = vm::toggleCamera,
                            onClose = vm::dismiss
                        )
                    }
                }

                composable(
                    route = CiravaDestinations.Main.CONVERSATION_SETTINGS,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CONVERSATION_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    val id = ConversationId(entry.arguments!!.getString(CiravaDestinations.Main.CONVERSATION_ID_ARG)!!)
                    ConversationSettingsScreen(
                        host = messaging,
                        conversationId = id,
                        onBack = { navController.popBackStack() },
                        // Left: neither this screen nor the conversation behind it is theirs any more.
                        onLeft = {
                            if (!navController.popBackStack(CiravaDestinations.Main.CONVERSATIONS, inclusive = false)) {
                                navController.popBackStack(CiravaDestinations.Main.CONVERSATION_DETAIL, inclusive = true)
                                selectTab(CiravaTab.Messages)
                            }
                        }
                    )
                }

                composable(CiravaDestinations.Main.SAFETY_SETTINGS) {
                    SafetySettingsScreen(
                        host = safety,
                        onBack = { navController.popBackStack() },
                        onEmergencyContacts = emergencyContacts?.let { { navController.navigate(CiravaDestinations.Main.EMERGENCY_CONTACTS) } }
                    )
                }

                composable(
                    route = CiravaDestinations.Main.CIRCLE_ASSISTANT,
                    arguments = listOf(navArgument(CiravaDestinations.Main.CIRCLE_ID_ARG) { type = NavType.StringType })
                ) { entry ->
                    assistant?.let { vm ->
                        val id = CircleId(entry.arguments!!.getString(CiravaDestinations.Main.CIRCLE_ID_ARG)!!)
                        LaunchedEffect(id) { vm.open(id) }
                        val state by vm.state.collectAsStateWithLifecycle()
                        com.cirava.app.features.assistant.AssistantScreen(
                            state = state,
                            onBack = { navController.popBackStack() },
                            onAsk = vm::ask,
                            onConfirm = vm::confirm,
                            onRetry = vm::retry,
                            onOpenMap = { selectTab(CiravaTab.Map) }
                        )
                    }
                }

                composable(CiravaDestinations.Main.EMERGENCY_CONTACTS) {
                    emergencyContacts?.let { vm ->
                        LaunchedEffect(Unit) { vm.refresh() }
                        com.cirava.app.features.safety.EmergencyContactsScreen(onBack = { navController.popBackStack() }, viewModel = vm)
                    }
                }

                composable(CiravaDestinations.Main.NOTIFICATIONS) {
                    NotificationSettingsScreen(host = notifications, onBack = { navController.popBackStack() })
                }

                composable(CiravaDestinations.Main.UNAVAILABLE) {
                    CiravaStateContainer {
                        Text(stringResource(R.string.cirava_nav_host_this_isn_t_available_to_you_any_more), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            stringResource(R.string.cirava_nav_host_the_notification_pointed_at_something_yo),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { navController.popBackStack(CiravaDestinations.Main.MAP, inclusive = false) }) { Text(stringResource(R.string.cirava_nav_host_back_to_the_map)) }
                    }
                }
            }
        }

        InAppNotificationBanners(
            messages = if (sessionState is SessionState.Authenticated) inApp else emptyList(),
            onOpen = { tapped = it.target },
            onDismiss = { notifications.dismissInApp(it.id) },
            // Below the status bar: the app draws edge to edge, and a banner over the clock hides both.
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding()
        )
        SnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
    }
}

/**
 * Suspends until the NavHost has set its graph. The host sits inside the app shell's Scaffold, whose
 * content is composed after these effects first run: navigating before then throws (seen with a
 * notification tap that opens the app).
 */
private suspend fun NavHostController.awaitGraph() {
    currentBackStackEntryFlow.first()
}

/** The one mapping from a typed target to a route. Lives here, next to the routes. */
private fun routeFor(target: NotificationTarget): String = when (target) {
    is NotificationTarget.OpenCircle -> CiravaDestinations.Main.circleDetail(target.circleId.value)
    NotificationTarget.OpenLocationSharing -> CiravaDestinations.Main.LOCATION
    NotificationTarget.OpenSession -> CiravaDestinations.Main.SESSION
    NotificationTarget.OpenNotificationSettings -> CiravaDestinations.Main.NOTIFICATIONS
    NotificationTarget.OpenSafety -> CiravaDestinations.Main.SAFETY
    NotificationTarget.OpenEmergencyContacts -> CiravaDestinations.Main.EMERGENCY_CONTACTS
    is NotificationTarget.OpenSafetyAlert -> CiravaDestinations.Main.safetyAlert(target.alertId.value)
    NotificationTarget.OpenDriving -> CiravaDestinations.Main.DRIVING
    is NotificationTarget.OpenConversation -> CiravaDestinations.Main.conversation(target.conversationId.value)
    NotificationTarget.OpenPlanner -> CiravaDestinations.Main.PLANNER
    NotificationTarget.OpenAutomations -> CiravaDestinations.Main.AUTOMATIONS
    is NotificationTarget.OpenAnnouncements -> CiravaDestinations.Main.PLANNER_ANNOUNCEMENTS
    is NotificationTarget.OpenGathering -> CiravaDestinations.Main.gathering(target.gatheringId.value)
}

/** One calm line while driving mode is on; otherwise none. */
private fun drivingStatusLine(state: DrivingOverviewState): UiText? {
    val active = (state as? DrivingOverviewState.Content)?.active ?: return null
    return res(R.string.nav_driving_status_on_since, DrivingCopy.time(active.startedAt))
}

/** One calm line for the circles screen, or none: the home experience stays a list of circles. */
private fun safetyStatusLine(state: SafetyOverviewState, now: Instant): UiText? {
    val content = state as? SafetyOverviewState.Content ?: return null
    return when {
        content.myOpenAlerts.isNotEmpty() -> res(R.string.nav_safety_status_your_alert_open)
        content.audienceOpenAlerts.isNotEmpty() -> res(R.string.nav_safety_status_someone_needs_attention)
        content.activeSession != null -> res(R.string.nav_safety_status_check_in_running, SafetyCopy.remainingInline(content.activeSession, now))
        else -> null
    }
}

