package com.cirava.app

import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.MutableStateFlow
import com.cirava.app.core.navigation.CiravaNavHost
import com.cirava.app.features.auth.AccountViewModel
import com.cirava.app.features.auth.AuthActions
import com.cirava.app.features.auth.GateState
import com.cirava.app.features.auth.SessionGateViewModel
import com.cirava.app.features.circles.CirclesViewModel
import com.cirava.app.features.driving.DrivingViewModel
import com.cirava.app.features.location.LocationViewModel
import com.cirava.app.features.map.MapViewModel
import com.cirava.app.features.messaging.MessagingViewModel
import com.cirava.app.features.notifications.NotificationsViewModel
import com.cirava.app.features.circles.PendingJoinStore
import com.cirava.app.features.notifications.PendingTargetStore
import com.cirava.app.features.place.PlacesViewModel
import com.cirava.app.features.safety.SafetyViewModel

/**
 * Root of the composable tree. Waits for the launch gate to resolve, then hands the
 * answer to the navigation host. While resolving it renders nothing: the window
 * background is already the theme background, so the user sees a steady surface
 * rather than a placeholder that gets replaced.
 */
@Composable
fun CiravaApp(
    gate: SessionGateViewModel = viewModel(),
    circles: CirclesViewModel = viewModel(),
    location: LocationViewModel = viewModel(),
    map: MapViewModel = viewModel(),
    places: PlacesViewModel = viewModel(),
    notifications: NotificationsViewModel = viewModel(),
    safety: SafetyViewModel = viewModel(),
    driving: DrivingViewModel = viewModel(),
    messaging: MessagingViewModel = viewModel(),
    account: AccountViewModel = viewModel(),
    cloudSharing: com.cirava.app.features.location.CloudSharingViewModel = viewModel(),
    placeSearch: com.cirava.app.features.place.search.PlaceSearchViewModel = viewModel(),
    trip: com.cirava.app.features.navigation.TripViewModel = viewModel(),
    planner: com.cirava.app.features.planner.PlannerViewModel = viewModel(),
    automation: com.cirava.app.features.automation.AutomationViewModel = viewModel(),
    emergencyContacts: com.cirava.app.features.safety.EmergencyContactsViewModel = viewModel(),
    assistant: com.cirava.app.features.assistant.AssistantViewModel = viewModel(),
    calls: com.cirava.app.features.calls.CallViewModel = viewModel(),
    privacy: com.cirava.app.features.privacy.PrivacyViewModel = viewModel(),
    membership: com.cirava.app.features.membership.MembershipViewModel = viewModel(),
    people: com.cirava.app.features.you.PeopleViewModel = viewModel(),
    pendingTargets: PendingTargetStore? = null,
    pendingJoins: PendingJoinStore? = null,
    onShareLink: (String) -> Unit = {}
) {
    val gateState by gate.gateState.collectAsStateWithLifecycle()
    val sessionState by gate.sessionState.collectAsStateWithLifecycle()
    val attemptState by gate.attemptState.collectAsStateWithLifecycle()
    val codeFailure by gate.codeFailure.collectAsStateWithLifecycle()
    val pendingTarget by (pendingTargets?.pending ?: MutableStateFlow(null)).collectAsStateWithLifecycle()
    val pendingJoin by (pendingJoins?.pending ?: MutableStateFlow(null)).collectAsStateWithLifecycle()

    // The one-time offer after an email-code sign-in (§75, docs/adr/0046). Raised here because this is
    // where both the gate and the account view model are in scope, and a dialog needs no route.
    val offerPasskey by gate.passkeyOffer.collectAsStateWithLifecycle()
    val activity = androidx.compose.ui.platform.LocalContext.current
    val thisPhone = androidx.compose.ui.res.stringResource(R.string.session_this_phone)
    if (offerPasskey && sessionState is com.cirava.app.domain.identity.SessionState.Authenticated) {
        com.cirava.app.features.auth.PasskeyOfferDialog(
            onCreate = {
                gate.dismissPasskeyOffer()
                account.addPasskey(activity, android.os.Build.MODEL ?: thisPhone)
            },
            onDismiss = gate::dismissPasskeyOffer
        )
    }

    when (val current = gateState) {
        GateState.Resolving -> Unit
        is GateState.Ready -> CiravaNavHost(
            startGraph = current.startGraph,
            sessionState = sessionState,
            attemptState = attemptState,
            circles = circles,
            location = location,
            cloudSharing = cloudSharing,
            placeSearch = placeSearch,
            trip = trip,
            planner = planner,
            automation = automation,
            emergencyContacts = emergencyContacts,
            assistant = assistant,
            calls = calls,
            privacy = privacy,
            membership = membership,
            people = people,
            map = map,
            places = places,
            notifications = notifications,
            safety = safety,
            driving = driving,
            messaging = messaging,
            account = account,
            codeFailure = codeFailure,
            pendingTarget = pendingTarget,
            onTargetConsumed = { pendingTargets?.consume() },
            pendingJoinLink = pendingJoin,
            onJoinLinkConsumed = { pendingJoins?.consume() },
            onShareLink = onShareLink,
            onOnboardingFinished = gate::completeOnboarding,
            auth = AuthActions(
                onRequestCode = gate::requestEmailCode,
                onVerifyCode = gate::verifyEmailCode,
                onUsePasskey = gate::signInWithPasskey,
                onCancel = gate::cancelSignIn
            ),
            onSignOut = gate::signOut
        )
    }
}
