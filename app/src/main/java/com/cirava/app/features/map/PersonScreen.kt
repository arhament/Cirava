package com.cirava.app.features.map

import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.R
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.BackLink
import com.cirava.app.core.design.component.FreshnessBadge
import com.cirava.app.core.design.component.PersonAvatar
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.core.text.resolve
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationAccuracyMode
import com.cirava.app.domain.location.cloud.distanceMetersTo
import com.cirava.app.domain.map.MapAvailability
import com.cirava.app.domain.map.MapMarker
import com.cirava.app.domain.map.MarkerKind
import com.cirava.app.features.location.CloudSharingHost
import com.cirava.app.features.location.ShareDuration
import com.cirava.app.features.location.Shareable
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.Circle
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.rememberCameraPositionState
import com.google.maps.android.compose.rememberUpdatedMarkerState
import java.time.Instant

/**
 * One person (2026-11-28): who they are, where they are and how sure that is, and what can be done about it. The
 * only place Route here lives. Built from what the map already holds, under the same server authorization: a person
 * who does not share with this viewer has no position here either. Their recent places come from the server under the
 * same grant, only since it began (2026-11-29).
 */
@Composable
fun PersonScreen(
    account: AccountId,
    map: MapHost,
    sharing: CloudSharingHost?,
    names: Map<AccountId, String>,
    onBack: () -> Unit,
    onMessage: (AccountId) -> Unit,
    onCall: ((AccountId) -> Unit)?,
    onNotifications: () -> Unit,
    modifier: Modifier = Modifier,
    openDirections: (Coordinate, String?) -> Unit = com.cirava.app.core.navigation.rememberOpenDirections()
) {
    SecureWindow()
    com.cirava.app.features.trust.RefreshPeopleOnOpen(account)
    val state by map.state.collectAsStateWithLifecycle()
    val addresses by map.addresses.collectAsStateWithLifecycle()
    val sharingUi = sharing?.ui?.collectAsStateWithLifecycle()?.value
    val view = personView(state.withNames(names), account)
    val visible = view.marker != null
    var reporting by remember { mutableStateOf(false) }
    // Which dialog opened is fixed when it opens: the block itself flips 'isBlocked', and the confirmation must not
    // turn into an Unblock offer under the person's finger (two phones, 2026-11-29). null: closed; true: unblock.
    var blockDialog by remember { mutableStateOf<Boolean?>(null) }
    val blocks = com.cirava.app.features.trust.rememberBlockDirectory()
    val isBlocked = blocks?.blocked?.collectAsStateWithLifecycle()?.value.orEmpty().any { it.account == account }
    blockDialog?.let { unblocking ->
        if (unblocking) com.cirava.app.features.trust.UnblockDialog(account, view.name, onDismiss = { blockDialog = null }, directory = blocks)
        else com.cirava.app.features.trust.BlockDialog(
            account, view.name,
            sharingLocationWithThem = sharingUi?.given?.any { it.grant.recipient == account } == true,
            onDismiss = { blockDialog = null },
            onAlsoReport = { reporting = true },
            directory = blocks
        )
    }
    if (reporting) com.cirava.app.features.trust.ReportSheet(
        subject = com.cirava.app.features.trust.ReportSubject.Person(
            account, view.name,
            hasPhoto = com.cirava.app.data.people.PersonPhotos.photos.collectAsStateWithLifecycle().value.containsKey(account.value),
            hasName = com.cirava.app.domain.identity.PersonNames.directory[account] != null
        ),
        onDismiss = { reporting = false }
    )
    val history by androidx.compose.runtime.produceState<com.cirava.app.domain.map.PersonHistory>(com.cirava.app.domain.map.PersonHistory.Loading, account, visible) {
        value = if (visible) map.history(account) else com.cirava.app.domain.map.PersonHistory.Unavailable
    }
    val mine = sharingUi?.given?.filter { it.grant.recipient == account }.orEmpty()
    val offers = sharingUi?.shareable?.filter { it.account == account }.orEmpty()
    PersonContent(
        view = view,
        address = view.marker?.let { addresses[it.id] },
        history = history,
        mapAvailable = state.availability == MapAvailability.Available,
        sharingWithThem = mine.map { (it.circleName ?: "") to it.grant.expiresAt },
        canShareWith = offers,
        busy = sharingUi?.busy == true,
        onBack = onBack,
        onRouteHere = view.marker?.let { m -> { openDirections(m.coordinate, view.name) } },
        onMessage = { onMessage(account) },
        onCall = onCall?.let { call -> { call(account) } },
        onNotifications = onNotifications,
        onStopSharing = { mine.forEach { sharing?.revoke(it.grant.id.value) } },
        onShare = { target, duration -> sharing?.share(target, duration.seconds) },
        modifier = modifier,
        onReport = { reporting = true },
        onBlock = if (blocks != null) ({ blockDialog = isBlocked }) else null,
        blocked = isBlocked
    )
}

/** What the person screen shows, derived purely from the map's state, so it is tested without a canvas. */
data class PersonView(
    val account: AccountId,
    val name: String,
    /** Their position, when this viewer may see it; null otherwise. */
    val marker: MapMarker?,
    /** Why there is no position, when there is none (not shared, stopped, never sent). */
    val hiddenReason: com.cirava.app.core.text.UiText?,
    /** A saved place visible to this viewer that they are at, if any. */
    val place: MapMarker?
)

/** A place counts as where someone is when their position is within this distance of it. */
internal const val AT_PLACE_METERS = 150.0

internal fun personView(state: MapScreenState, account: AccountId): PersonView {
    val marker = state.markers.firstOrNull { it.kind == MarkerKind.Member && it.account == account }
    val hidden = state.hidden.firstOrNull { it.account == account }
    return PersonView(
        account = account,
        name = state.nameOf(account),
        marker = marker,
        hiddenReason = if (marker == null) hidden?.description else null,
        place = marker?.let { m -> placeAt(m, state.markers) }
    )
}

/**
 * The nearest saved place within [AT_PLACE_METERS] of [person], among the places this viewer can see. None for an
 * approximate position: it is blurred to about a neighbourhood on purpose, and "At Home" from it was a precise claim
 * the person never shared (two phones, 2026-11-29).
 */
internal fun placeAt(person: MapMarker, markers: List<MapMarker>): MapMarker? =
    if (person.accuracyMode == LocationAccuracyMode.Approximate) null else markers.filter { it.kind == MarkerKind.Place }
        .map { it to it.coordinate.distanceMetersTo(person.coordinate) }
        .filter { it.second <= AT_PLACE_METERS }
        .minByOrNull { it.second }?.first

/**
 * Until when this person sees you, from each grant's end (null: until you stop). Shared in more than one circle, the
 * longest decides, and any "until you stop" means until you stop. Null for "until you stop".
 */
internal fun sharingUntil(ends: List<Instant?>): Instant? = if (ends.isEmpty() || ends.any { it == null }) null else ends.filterNotNull().max()

@Composable
fun PersonContent(
    view: PersonView,
    mapAvailable: Boolean,
    sharingWithThem: List<Pair<String, Instant?>>,
    canShareWith: List<Shareable>,
    busy: Boolean,
    onBack: () -> Unit,
    onRouteHere: (() -> Unit)?,
    onMessage: () -> Unit,
    onCall: (() -> Unit)?,
    onNotifications: () -> Unit,
    onStopSharing: () -> Unit,
    onShare: (Shareable, ShareDuration) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens reporting for this person (2026-11-29); null hides it. */
    onReport: (() -> Unit)? = null,
    /** Opens Block, or Unblock when [blocked] (2026-11-29); null hides it. */
    onBlock: (() -> Unit)? = null,
    blocked: Boolean = false,
    /** Where they are in words, when not at a saved place and the phone could name it (2026-11-29). */
    address: String? = null,
    /** Their recent places (2026-11-29); shown only while they share with this viewer. */
    history: com.cirava.app.domain.map.PersonHistory = com.cirava.app.domain.map.PersonHistory.Unavailable
) {
    Scaffold(modifier = modifier.fillMaxSize().testTag("person.screen")) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) { BackLink(stringResource(R.string.person_back), onClick = onBack) }
                // Report lives behind "More", not as a button on every screen (2026-11-29).
                onReport?.let { report ->
                    var menu by remember { mutableStateOf(false) }
                    val moreDescription = stringResource(R.string.person_more_options, view.name)
                    Box {
                        androidx.compose.material3.IconButton(onClick = { menu = true }, modifier = Modifier.testTag("person.more").semantics { contentDescription = moreDescription }) {
                            androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.MoreVert, contentDescription = null)
                        }
                        androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.report_person_menu, view.name)) },
                                onClick = { menu = false; report() },
                                modifier = Modifier.testTag("person.report")
                            )
                            onBlock?.let { blockOrUnblock ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(stringResource(if (blocked) R.string.unblock_menu else R.string.block_menu, view.name)) },
                                    onClick = { menu = false; blockOrUnblock() },
                                    modifier = Modifier.testTag("person.block")
                                )
                            }
                        }
                    }
                }
            }
            val m = view.marker
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.md)) {
                PersonAvatar(name = view.name, key = view.account.value, size = 72.dp, freshness = m?.freshness, dimmed = m == null)
                Column(modifier = Modifier.weight(1f)) {
                    Text(view.name, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("person.name"))
                    if (m != null) {
                        m.freshness?.let { FreshnessBadge(freshness = it, ageLabel = m.ageLabel?.resolve() ?: "") }
                        Text(
                            if (m.accuracyMode == LocationAccuracyMode.Approximate) stringResource(R.string.person_approximate)
                            else stringResource(R.string.person_precise, (m.accuracyRadiusMeters ?: 0f).toInt()),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // Battery, with its own age when it is older than the position's (2026-11-29).
                        Text(
                            m.battery?.let { b -> stringResource(R.string.person_battery, batteryLabel(b)) } ?: stringResource(R.string.person_battery_unknown),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("person.battery")
                        )
                    } else {
                        Text(view.hiddenReason?.resolve() ?: stringResource(R.string.person_not_sharing), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("person.hidden"))
                    }
                }
            }

            if (m != null) {
                Text(
                    view.place?.let { stringResource(R.string.person_at_place, it.label.resolve()) }
                        ?: address?.let { stringResource(R.string.person_near, it) } ?: stringResource(R.string.person_no_place),
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("person.place")
                )
                if (mapAvailable) PersonMap(m, Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(20.dp)))
            }

            // Actions for this one person. Route here lives here, and only here.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                onRouteHere?.let { FilledTonalButton(onClick = it, modifier = Modifier.testTag("person.route")) { Text(stringResource(R.string.map_route_here)) } }
                OutlinedButton(onClick = onMessage, modifier = Modifier.testTag("person.message")) { Text(stringResource(R.string.person_message)) }
                onCall?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("person.call")) { Text(stringResource(R.string.person_call)) } }
                OutlinedButton(onClick = onNotifications, modifier = Modifier.testTag("person.notifications")) { Text(stringResource(R.string.person_notifications)) }
            }

            HorizontalDivider()
            // Your own sharing with this person: changed here without touching anyone else's.
            Text(stringResource(R.string.person_your_sharing), style = MaterialTheme.typography.titleSmall)
            if (sharingWithThem.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    // For how long, as chosen (two phones, 2026-11-29: "1 hour" was chosen and then not said anywhere here).
                    // Shared in more than one circle: the longest one decides.
                    val until = sharingUntil(sharingWithThem.map { it.second })
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.person_they_see_you, view.name), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("person.sharing"))
                        Text(
                            until?.let { stringResource(R.string.person_sharing_until, clockTime(it)) } ?: stringResource(R.string.cloud_sharing_until_you_stop),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("person.sharing.until")
                        )
                    }
                    TextButton(onClick = onStopSharing, enabled = !busy, modifier = Modifier.testTag("person.stopSharing")) { Text(stringResource(R.string.person_stop_sharing)) }
                }
            } else if (canShareWith.isNotEmpty()) {
                var picking by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.person_they_dont_see_you, view.name), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { picking = !picking }, enabled = !busy, modifier = Modifier.testTag("person.share")) { Text(stringResource(if (picking) R.string.cloud_sharing_cancel else R.string.cloud_sharing_share)) }
                }
                if (picking) FlowRow(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                    ShareDuration.entries.forEach { d -> OutlinedButton(onClick = { picking = false; onShare(canShareWith.first(), d) }) { Text(stringResource(d.label)) } }
                }
            } else Text(stringResource(R.string.person_they_dont_see_you, view.name), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

            if (m != null) {
                HorizontalDivider()
                PersonHistorySection(history)
            }
        }
    }
}

/** Recent places: each stop with where, when and how long, newest first (2026-11-29). */
@Composable
private fun PersonHistorySection(history: com.cirava.app.domain.map.PersonHistory) {
    Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs), modifier = Modifier.fillMaxWidth().testTag("person.history")) {
        Text(stringResource(R.string.person_history_title), style = MaterialTheme.typography.titleSmall)
        val quiet = MaterialTheme.colorScheme.onSurfaceVariant
        when (history) {
            com.cirava.app.domain.map.PersonHistory.Loading -> Text(stringResource(R.string.person_history_loading), style = MaterialTheme.typography.bodySmall, color = quiet)
            com.cirava.app.domain.map.PersonHistory.Unavailable -> Text(stringResource(R.string.person_history_unavailable), style = MaterialTheme.typography.bodySmall, color = quiet, modifier = Modifier.testTag("person.history.unavailable"))
            is com.cirava.app.domain.map.PersonHistory.Loaded -> {
                Text(stringResource(R.string.person_history_since, clockTime(history.since)), style = MaterialTheme.typography.bodySmall, color = quiet)
                if (history.stays.isEmpty()) Text(stringResource(R.string.person_history_empty), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("person.history.empty"))
                history.stays.forEachIndexed { i, s ->
                    Column(Modifier.fillMaxWidth().padding(vertical = CiravaSpacing.xs).testTag("person.history.stay.$i")) {
                        Text(s.place?.resolve() ?: s.address ?: stringResource(R.string.person_history_unnamed), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.person_history_span, clockTime(s.stay.from), clockTime(s.stay.to), stayLength(s.stay.duration)),
                            style = MaterialTheme.typography.bodySmall, color = quiet
                        )
                    }
                }
            }
        }
    }
}

/** "9:10 AM" today, "Sat 9:10 AM" on another day, in the phone's own zone and format. */
@Composable
private fun clockTime(at: Instant): String {
    val zone = java.time.ZoneId.systemDefault()
    val time = java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).withZone(zone).format(at)
    val today = java.time.LocalDate.now(zone)
    return if (at.atZone(zone).toLocalDate() == today) time
    else java.time.format.DateTimeFormatter.ofPattern("EEE").withZone(zone).format(at) + " " + time
}

@Composable
private fun stayLength(d: java.time.Duration): String {
    val h = d.toHours().toInt(); val m = (d.toMinutes() % 60).toInt()
    return if (h > 0) stringResource(R.string.history_duration_hm, h, m) else stringResource(R.string.history_duration_m, m)
}

@Composable
private fun PersonMap(m: MapMarker, modifier: Modifier) {
    val position = LatLng(m.coordinate.latitude, m.coordinate.longitude)
    val camera = rememberCameraPositionState { this.position = CameraPosition.fromLatLngZoom(position, 15f) }
    val tint = MaterialTheme.colorScheme.primary
    val name = m.label.resolve()
    Box(modifier.testTag("person.map")) {
        GoogleMap(
            cameraPositionState = camera,
            uiSettings = MapUiSettings(zoomControlsEnabled = false, mapToolbarEnabled = false, myLocationButtonEnabled = false),
            modifier = Modifier.fillMaxSize()
        ) {
            Marker(state = rememberUpdatedMarkerState(position), title = name)
            m.accuracyRadiusMeters?.let { r ->
                Circle(center = position, radius = r.toDouble(), strokeColor = tint, fillColor = tint.copy(alpha = 0.12f), strokeWidth = 3f)
            }
        }
    }
}
