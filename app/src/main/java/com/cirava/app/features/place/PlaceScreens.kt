package com.cirava.app.features.place

import com.cirava.app.core.text.resolve
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.core.design.component.EmptyState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.PlaceStoreStatus
import com.cirava.app.ui.theme.CiravaTheme
import java.time.Instant

/**
 * Every saved place, each one labelled with its kind, scope and source. Search is
 * offered when the build can answer it ([onSearch]); otherwise the screen says so
 * rather than showing a disabled box.
 */
@Composable
fun PlacesListScreen(
    state: PlacesListState,
    onBack: () -> Unit,
    onOpen: (PlaceId) -> Unit,
    onOpenMap: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                com.cirava.app.core.design.component.BackLink(stringResource(R.string.place_screens_back), onClick = onBack)
                Text(stringResource(R.string.place_screens_places), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenMap) { Text(stringResource(R.string.place_screens_map)) }
            }

            PlaceCopy.storeStatus(state.status)?.let { (message, detail) ->
                DegradedBanner(message = message.resolve(), detail = detail.resolve(), actionLabel = stringResource(R.string.place_screens_clear_saved_places), onAction = onReset)
            }

            if (onSearch != null) {
                Button(onClick = onSearch, modifier = Modifier.padding(horizontal = CiravaSpacing.lg).testTag("places.search")) { Text(stringResource(R.string.place_screens_find_a_place)) }
            } else {
                Text(
                    stringResource(R.string.place_screens_place_search_isn_t_available_on_this_bui),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = CiravaSpacing.lg)
                )
            }

            when {
                state.status == PlaceStoreStatus.Loading -> Unit
                state.places.isEmpty() && state.status == PlaceStoreStatus.Ready -> EmptyState(
                    title = stringResource(R.string.place_screens_no_saved_places),
                    description = stringResource(R.string.place_screens_a_place_is_somewhere_that_matters_home_s),
                    actionLabel = stringResource(R.string.place_screens_choose_a_spot_on_the_map),
                    onAction = onOpenMap
                )
                else -> LazyColumn(
                    contentPadding = PaddingValues(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)
                ) {
                    items(state.places, key = { it.id.value }) { place -> PlaceRow(place) { onOpen(place.id) } }
                }
            }
        }
    }
}

@Composable
private fun PlaceRow(place: Place, onClick: () -> Unit) {
    val kind = place.kind.takeIf { it.isSingular }?.let { PlaceCopy.kind(it) }
    val description = UiText.Join(listOfNotNull(place.name.raw(), kind, PlaceCopy.scope(place.scope), PlaceCopy.source(place.source)), R.string.list_separator_comma).resolve()
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(place.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                UiText.Join(listOfNotNull(kind, PlaceCopy.scope(place.scope), PlaceCopy.source(place.source)), R.string.list_separator_dot).resolve(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** The map already chose the coordinate; this screen asks for a name and what the place is, and states what will be stored. */
@Composable
fun CreatePlaceScreen(
    coordinate: Coordinate,
    onSave: (name: String, kind: PlaceKind) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    var name by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(PlaceKind.Custom) }
    val valid = Place.isValidName(name)
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Text(stringResource(R.string.place_screens_new_place), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.place_screens_name)) },
                singleLine = true,
                isError = name.isNotEmpty() && !valid,
                supportingText = { if (name.trim().length > Place.MAX_NAME_LENGTH) Text(pluralStringResource(R.plurals.place_keep_name_under, Place.MAX_NAME_LENGTH, Place.MAX_NAME_LENGTH)) },
                modifier = Modifier.fillMaxWidth()
            )
            Text(stringResource(R.string.place_spot, PlaceCopy.coordinate(coordinate)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.place_screens_this_place_is_my), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                PlaceKind.entries.forEach { k ->
                    FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(PlaceCopy.kind(k).resolve()) }, modifier = Modifier.testTag("place.new.kind.${k.name}"))
                }
            }
            Text(
                stringResource(R.string.place_screens_private_only_you_stored_encrypted_on_thi),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm, Alignment.End)) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.place_screens_cancel)) }
                Button(enabled = valid, onClick = { onSave(name.trim(), kind) }) { Text(stringResource(R.string.place_screens_save_place)) }
            }
        }
    }
}

/** One place: what it is, what is stored about it, and the three things its owner can do. */
@Composable
fun PlaceDetailScreen(
    place: Place?,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onSetKind: (PlaceKind) -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    /** Turn-by-turn to this place in the phone's maps app. Null offers no button. */
    onDirections: ((Place) -> Unit)? = null,
    /** "Tell my circle when I arrive / leave" ([PlaceAlerts]). Unavailable shows nothing. */
    alerts: PlaceAlertsState = PlaceAlertsState.Unavailable,
    onSetAlert: (circle: CircleId, arrive: Boolean, on: Boolean, message: String) -> Unit = { _, _, _, _ -> },
    onRetryAlerts: () -> Unit = {}
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        if (place == null) {
            CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
                Text(stringResource(R.string.place_screens_this_place_no_longer_exists), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onBack) { Text(stringResource(R.string.place_screens_back_to_places)) }
            }
            return@Scaffold
        }
        var name by rememberSaveable(place.id.value) { mutableStateOf(place.name) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.md),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.place_screens_places)) }
            Text(place.name, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.place_scope_source, PlaceCopy.scope(place.scope).resolve(), PlaceCopy.source(place.source).resolve()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(stringResource(R.string.place_spot, PlaceCopy.coordinate(place.coordinate)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            place.address?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            onDirections?.let { go ->
                Button(onClick = { go(place) }, modifier = Modifier.testTag("place.directions")) { Text(stringResource(R.string.directions_open)) }
            }

            if (alerts != PlaceAlertsState.Unavailable) {
                HorizontalDivider()
                PlaceAlertsSection(place, alerts, onSetAlert, onRetryAlerts)
            }

            HorizontalDivider()

            // What this place is to its owner. One Home, School and Work each; the service refuses a second and says which place holds it.
            Text(stringResource(R.string.place_screens_this_place_is_my), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                PlaceKind.entries.forEach { k ->
                    FilterChip(selected = place.kind == k, onClick = { if (place.kind != k) onSetKind(k) }, label = { Text(PlaceCopy.kind(k).resolve()) }, modifier = Modifier.testTag("place.kind.${k.name}"))
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.place_screens_name)) },
                singleLine = true,
                isError = name.isNotEmpty() && !Place.isValidName(name),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Button(enabled = Place.isValidName(name) && name.trim() != place.name, onClick = { onRename(name.trim()) }) { Text(stringResource(R.string.place_screens_rename)) }
                OutlinedButton(onClick = onMove) { Text(stringResource(R.string.place_screens_move_on_map)) }
            }
            var confirmingDelete by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
            OutlinedButton(onClick = { confirmingDelete = true }, modifier = Modifier.testTag("place.delete")) { Text(stringResource(R.string.place_screens_delete_place)) }
            if (confirmingDelete) {
                com.cirava.app.core.design.component.ConfirmDialog(
                    title = stringResource(R.string.place_delete_confirm_title),
                    body = stringResource(R.string.place_delete_confirm_body),
                    confirmLabel = stringResource(R.string.confirm_delete),
                    onConfirm = onDelete,
                    onDismiss = { confirmingDelete = false },
                    tag = "place.delete"
                )
            }
            Text(
                stringResource(R.string.place_screens_deleting_removes_it_from_this_phone_it_w),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * One switch per circle and direction. Each switch names the circle and the exact message, so turning it on
 * is an informed choice rather than a setting whose effect has to be guessed.
 */
@Composable
private fun PlaceAlertsSection(
    place: Place,
    alerts: PlaceAlertsState,
    onSetAlert: (CircleId, Boolean, Boolean, String) -> Unit,
    onRetry: () -> Unit
) {
    val arrived = stringResource(R.string.place_alerts_arrived_message, place.name)
    val left = stringResource(R.string.place_alerts_left_message, place.name)
    Column(verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs), modifier = Modifier.testTag("place.alerts")) {
        Text(stringResource(R.string.place_alerts_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        when (alerts) {
            PlaceAlertsState.Unavailable -> Unit
            PlaceAlertsState.Loading -> Text(stringResource(R.string.emergency_contacts_loading), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            is PlaceAlertsState.Failed -> {
                Text(alerts.reason.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onRetry) { Text(stringResource(R.string.place_alerts_try_again)) }
            }
            is PlaceAlertsState.Content -> {
                if (alerts.rows.isEmpty()) {
                    Text(stringResource(R.string.place_alerts_no_circles), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                alerts.rows.forEach { row ->
                    AlertSwitch(
                        label = stringResource(R.string.place_alerts_arrive, row.circleName),
                        checked = row.arrive,
                        enabled = !alerts.busy,
                        tag = "place.alerts.arrive.${row.circleId.value}"
                    ) { on -> onSetAlert(row.circleId, true, on, arrived) }
                    AlertSwitch(
                        label = stringResource(R.string.place_alerts_leave, row.circleName),
                        checked = row.leave,
                        enabled = !alerts.busy,
                        tag = "place.alerts.leave.${row.circleId.value}"
                    ) { on -> onSetAlert(row.circleId, false, on, left) }
                }
                if (alerts.rows.isNotEmpty()) {
                    Text(
                        stringResource(R.string.place_alerts_detail, arrived, left),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AlertSwitch(label: String, checked: Boolean, enabled: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .testTag(tag)
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Preview(name = "Places · light", showBackground = true)
@Composable
private fun PlacesPreview() {
    val now = Instant.parse("2026-09-16T12:00:00Z")
    val home = Place(PlaceId("p1"), AccountId("acct_me"), PlaceScope.Private, stringResource(R.string.place_screens_home), Coordinate(48.8, 2.3), null, PlaceSource.UserCreated, now, now)
    CiravaTheme {
        PlacesListScreen(PlacesListState(PlaceStoreStatus.Ready, listOf(home)), onBack = {}, onOpen = {}, onOpenMap = {}, onReset = {})
    }
}
