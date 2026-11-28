package com.cirava.app.features.location

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.raw
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.AccuracyIndicator
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.FreshnessBadge
import com.cirava.app.core.design.component.PermissionPrompt
import com.cirava.app.core.design.component.SharingIndicator
import com.cirava.app.core.design.component.SharingMode
import com.cirava.app.domain.location.LocationPresentationModel
import com.cirava.app.domain.location.LocationRemediation
import com.cirava.app.domain.location.share.Viewer
import com.cirava.app.ui.theme.CiravaTheme
import java.util.Locale

/**
 * The engine's own surface: what Cirava knows about *this* device, and who can see
 * it. Not a map, deliberately — the coordinate is shown as numbers with its accuracy
 * and age beside it, because a dot on a map claims a certainty this phase cannot
 * verify (UX_SYSTEM.md: no dot without context).
 *
 * Lifecycle: collection follows the screen. Leaving it stops the platform listener;
 * returning restarts it only if the person had started it. The platform permission
 * dialog is launched from a tap and never automatically.
 */
@Composable
fun LocationScreen(
    host: LocationHost,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    cloud: CloudSharingHost? = null
) {
    val presentation by host.presentation.collectAsStateWithLifecycle()
    val viewers by host.viewers.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current

    LifecycleStartEffect(host) {
        host.screenStarted()
        onStopOrDispose { host.screenStopped() }
    }
    LifecycleResumeEffect(host) {
        host.resumed()
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        host.onPermissionResult(
            PermissionResult(
                fineGranted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true,
                coarseGranted = result[Manifest.permission.ACCESS_COARSE_LOCATION] == true,
                canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) ?: true
            )
        )
    }

    LocationScreenContent(
        presentation = presentation,
        viewers = viewers,
        cloud = cloud,
        onBack = onBack,
        onRemediate = { remediation ->
            when (remediation) {
                LocationRemediation.RequestPermission -> {
                    // Asking both lets Android 12+ offer the approximate-only choice.
                    host.startCollecting()
                    permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
                LocationRemediation.OpenAppSettings -> runCatching { context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                ) }
                LocationRemediation.OpenLocationSettings ->
                    runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                LocationRemediation.StartCollecting -> host.startCollecting()
                LocationRemediation.StopCollecting -> host.stopCollecting()
            }
        },
        modifier = modifier
    )
}

/** Pure rendering, so previews and tests can drive every state without a platform. */
@Composable
fun LocationScreenContent(
    presentation: LocationPresentationModel,
    viewers: List<Viewer>,
    onBack: () -> Unit,
    onRemediate: (LocationRemediation) -> Unit,
    modifier: Modifier = Modifier,
    cloud: CloudSharingHost? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            com.cirava.app.core.design.component.BackLink(stringResource(R.string.location_back), onClick = onBack)
            Text(stringResource(R.string.location_your_location), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

            // With the location service: what the server holds and what the person decided, never the old local list
            // (it said "Not sharing" while sharing, two-phone run 2026-11-28).
            if (cloud != null) {
                val sharing by cloud.ui.collectAsStateWithLifecycle()
                val (mode, count) = sharingChip(sharing)
                SharingIndicator(mode = mode, viewerCount = count)
            } else SharingIndicator(
                mode = if (viewers.isEmpty()) SharingMode.Off else SharingMode.Precise,
                viewerCount = viewers.size.takeIf { it > 0 }
            )

            presentation.caveats.forEach { DegradedBanner(message = it.resolve()) }

            when (presentation.remediation) {
                LocationRemediation.RequestPermission,
                LocationRemediation.OpenAppSettings -> PermissionPrompt(
                    title = presentation.headline.resolve(),
                    benefit = presentation.detail?.resolve() ?: "",
                    grantLabel = LocationCopy.remediation(presentation.remediation).resolve(),
                    onGrant = { onRemediate(presentation.remediation) }
                )
                else -> StatusCard(presentation, onRemediate)
            }

            if (cloud != null) {
                // The server's answer to "who can see me", and the switches that decide what this phone sends (docs/adr/0038).
                CloudSharingSection(cloud, now = java.time.Instant.now())
            } else {
                HorizontalDivider()
                Text(stringResource(R.string.location_who_may_see_this), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                if (viewers.isEmpty()) {
                    Text(
                        stringResource(R.string.location_no_one_being_in_a_circle_never_shares_yo),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    viewers.forEach { v ->
                        Text(
                            v.grant.expiresAt?.let {
                                stringResource(
                                    R.string.location_viewer_allowed_until,
                                    com.cirava.app.domain.identity.PersonNames.of(v.account),
                                    com.cirava.app.core.design.component.PhoneClock.dateAndTimeFormatter().withZone(java.time.ZoneId.systemDefault()).format(it)
                                )
                            } ?: stringResource(R.string.location_viewer_allowed, com.cirava.app.domain.identity.PersonNames.of(v.account)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                Text(
                    stringResource(R.string.location_nothing_leaves_this_phone_on_this_build),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun StatusCard(p: LocationPresentationModel, onRemediate: (LocationRemediation) -> Unit) {
    Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
            Text(p.headline.resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            p.detail?.let { Text(it.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }

            if (p.coordinate != null && p.freshness != null && p.ageLabel != null && p.accuracyMode != null) {
                val coords = String.format(Locale.US, "%.4f, %.4f", p.coordinate.latitude, p.coordinate.longitude)
                FreshnessBadge(freshness = p.freshness, ageLabel = p.ageLabel.resolve())
                val coordsDescription = if (p.isLastKnown) stringResource(R.string.location_last_known_coordinates, coords) else stringResource(R.string.location_coordinates, coords)
                AccuracyIndicator(mode = p.accuracyMode, accuracyRadiusMeters = p.accuracyRadiusMeters)
                Text(
                    text = coords,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { contentDescription = coordsDescription }
                )
                if (p.isLastKnown) {
                    Text(stringResource(R.string.location_last_known_not_from_this_session), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            p.remediation?.let { r ->
                Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    when (r) {
                        LocationRemediation.StopCollecting -> OutlinedButton(onClick = { onRemediate(r) }) { Text(LocationCopy.remediation(r).resolve()) }
                        else -> Button(onClick = { onRemediate(r) }) { Text(LocationCopy.remediation(r).resolve()) }
                    }
                }
            }
        }
    }
}

@Preview(name = "Location · idle · light", showBackground = true)
@Composable
private fun IdlePreview() {
    CiravaTheme {
        LocationScreenContent(
            presentation = LocationPresentationModel(
                headline = stringResource(R.string.location_not_collecting_location).raw(),
                detail = stringResource(R.string.location_nothing_is_being_tracked_start_to_see_wh).raw(),
                remediation = LocationRemediation.StartCollecting,
                coordinate = null, accuracyRadiusMeters = null, accuracyMode = null, freshness = null,
                ageLabel = null, capturedAt = null, source = null, isLastKnown = false, isCollecting = false,
                caveats = emptyList()
            ),
            viewers = emptyList(), onBack = {}, onRemediate = {}
        )
    }
}

/** The header chip from the sharing state (docs/adr/0054): on only when the person shares and somebody may see them. */
internal fun sharingChip(ui: CloudSharingUi): Pair<SharingMode, Int?> {
    val seen = ui.given.size
    if (!ui.enabled || seen == 0) return SharingMode.Off to null
    // Nothing can be sent while Android withholds location or it is switched off (two phones, 2026-11-28: the chip said
    // "Sharing" with location denied). Waiting for a fix, offline or paused in the background still counts as sharing.
    val blocked = (ui.publication as? com.cirava.app.domain.location.cloud.LocationPublicationState.Paused)?.reason in
        setOf(com.cirava.app.domain.location.cloud.PauseReason.PermissionRestricted, com.cirava.app.domain.location.cloud.PauseReason.ServicesDisabled)
    if (blocked) return SharingMode.Off to null
    return (if (ui.precision == com.cirava.app.domain.location.LocationPrecision.Approximate) SharingMode.Approximate else SharingMode.Precise) to seen
}
