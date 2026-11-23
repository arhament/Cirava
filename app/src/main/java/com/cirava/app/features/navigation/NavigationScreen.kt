package com.cirava.app.features.navigation

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.data.navigation.GoogleNavigationBoundary
import com.cirava.app.domain.navigation.GuidanceAvailability
import com.cirava.app.domain.navigation.GuidanceState
import com.google.android.libraries.navigation.NavigationView
import java.time.Instant

/**
 * Turn-by-turn navigation. The guidance view is the Navigation SDK's own — Google renders
 * the manoeuvres, the lane guidance and the voice, because a hand-drawn imitation would
 * be a lie about what the app knows (docs/adr/0043).
 *
 * Around it, Cirava keeps what is Cirava's: the destination in the person's own words,
 * the trip's ETA with its provenance, and one obvious way out. The screen owns the view's
 * lifecycle explicitly, because `NavigationView` is an Android view with its own
 * `onCreate`/`onStart`/`onResume`/`onPause`/`onStop`/`onDestroy` contract that Compose
 * does not drive for it.
 *
 * Nothing here starts guidance on its own. A person taps Navigate; if the provider's
 * terms are unaccepted the screen asks, using the provider's own dialog, and never
 * accepts on their behalf.
 */
@Composable
fun NavigationScreen(
    host: TripHost,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    now: Instant = Instant.now()
) {
    val ui by host.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    SecureWindow()

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                com.cirava.app.core.design.component.BackLink(stringResource(R.string.navigation_map), onClick = onBack)
                Text(stringResource(R.string.navigation_navigation), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = { host.stopGuidance(); onBack() }, modifier = Modifier.testTag("nav.exit")) { Text(stringResource(R.string.navigation_exit)) }
            }

            val trip = ui.snapshot.trip
            when {
                trip == null -> CiravaStateContainer(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.navigation_no_trip_to_navigate), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(R.string.navigation_choose_a_destination_on_the_map_and_star),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = onBack) { Text(stringResource(R.string.navigation_back_to_the_map)) }
                }

                ui.guidance.availability == GuidanceAvailability.TermsNotAccepted -> CiravaStateContainer(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.navigation_navigation_needs_google_s_terms), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(R.string.navigation_turn_by_turn_guidance_is_provided_by_goo),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            val current = activity ?: return@Button
                            GoogleNavigationBoundary.showTermsDialog(current, current.getString(R.string.app_name)) { accepted ->
                                if (accepted) host.startGuidance()
                            }
                        },
                        modifier = Modifier.testTag("nav.terms")
                    ) { Text(stringResource(R.string.navigation_review_the_terms)) }
                }

                ui.guidance.availability != GuidanceAvailability.Ready -> CiravaStateContainer(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.navigation_turn_by_turn_isn_t_available), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        (GuidanceCopy.unavailable(ui.guidance) ?: GuidanceCopy.NAV_NOT_CONFIGURED).resolve(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("nav.unavailable")
                    )
                    Text(
                        stringResource(R.string.navigation_the_trip_its_route_and_its_eta_still_wor),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = onBack) { Text(stringResource(R.string.navigation_back_to_the_map)) }
                }

                else -> Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    GuidanceView(modifier = Modifier.fillMaxSize())
                    if (ui.guidance.state != GuidanceState.Guiding) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.align(Alignment.TopCenter).padding(CiravaSpacing.md)
                        ) {
                            Text(
                                if (ui.guidance.state == GuidanceState.Preparing) stringResource(R.string.navigation_getting_the_route_ready) else stringResource(R.string.navigation_tap_navigate_to_start_guidance),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(CiravaSpacing.sm).testTag("nav.notguiding")
                            )
                        }
                    }
                }
            }

            // Cirava's own line under the guidance: the destination and where the ETA came from.
            trip?.let {
                Surface(tonalElevation = CiravaElevation.raised, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                        Text(it.destination.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("nav.destination"))
                        Text(GuidanceCopy.eta(ui.guidance.progress?.toEta(now) ?: ui.snapshot.eta, now).resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("nav.eta"))
                        ui.guidance.progress?.let { progress ->
                            Text(
                                GuidanceCopy.remaining(progress.metresRemaining, progress.delay).resolve(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                            if (ui.guidance.state == GuidanceState.Guiding) {
                                OutlinedButton(onClick = { host.stopGuidance() }, modifier = Modifier.testTag("nav.stop")) { Text(stringResource(R.string.navigation_stop_navigation)) }
                            } else if (ui.guidance.canStart) {
                                Button(onClick = { host.startGuidance() }, modifier = Modifier.testTag("nav.start")) { Text(stringResource(R.string.navigation_navigate)) }
                            } else {
                                // Cirava's own guidance is not available on this build or phone: the
                                // phone's maps app still gives turn-by-turn from here.
                                val openDirections = com.cirava.app.core.navigation.rememberOpenDirections()
                                ui.snapshot.trip?.destination?.let { d ->
                                    Button(onClick = { openDirections(d.coordinate, d.label) }, modifier = Modifier.testTag("nav.directions")) {
                                        Text(stringResource(R.string.directions_open))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The SDK's guidance view, with its lifecycle driven by hand. `NavigationView` is not
 * lifecycle-aware on its own: it must be told onCreate → onStart → onResume, and the
 * mirror on the way out, or it leaks its renderer and its location listeners.
 */
@Composable
private fun GuidanceView(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = remember {
        NavigationView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            onCreate(null)
            setNavigationUiEnabled(true)
        }
    }
    DisposableEffect(view) {
        view.onStart()
        view.onResume()
        onDispose {
            view.onPause()
            view.onStop()
            view.onDestroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier.testTag("nav.view"))
}
