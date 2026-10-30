package com.cirava.app.features.place

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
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
                com.cirava.app.core.design.component.BackLink("Back", onClick = onBack)
                Text("Places", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenMap) { Text("Map") }
            }

            PlaceCopy.storeStatus(state.status)?.let { (message, detail) ->
                DegradedBanner(message = message, detail = detail, actionLabel = "Clear saved places", onAction = onReset)
            }

            if (onSearch != null) {
                Button(onClick = onSearch, modifier = Modifier.padding(horizontal = CiravaSpacing.lg).testTag("places.search")) { Text("Find a place") }
            } else {
                Text(
                    "Place search isn't available on this build yet. Add a place by choosing a spot on the map.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = CiravaSpacing.lg)
                )
            }

            when {
                state.status == PlaceStoreStatus.Loading -> Unit
                state.places.isEmpty() && state.status == PlaceStoreStatus.Ready -> EmptyState(
                    title = "No saved places",
                    description = "A place is somewhere that matters — home, school, a friend's. It stays private to you unless you choose otherwise, and it never leaves this phone.",
                    actionLabel = "Choose a spot on the map",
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
    val description = listOfNotNull(place.name, kind, PlaceCopy.scope(place.scope), PlaceCopy.source(place.source)).joinToString(", ")
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(place.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                listOfNotNull(kind, PlaceCopy.scope(place.scope), PlaceCopy.source(place.source)).joinToString(" · "),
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
            Text("New place", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                isError = name.isNotEmpty() && !valid,
                supportingText = { if (name.trim().length > Place.MAX_NAME_LENGTH) Text("Keep it under ${Place.MAX_NAME_LENGTH} characters") },
                modifier = Modifier.fillMaxWidth()
            )
            Text("Spot: ${PlaceCopy.coordinate(coordinate)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("This place is my…", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                PlaceKind.entries.forEach { k ->
                    FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(PlaceCopy.kind(k)) }, modifier = Modifier.testTag("place.new.kind.${k.name}"))
                }
            }
            Text(
                "Private — only you. Stored encrypted on this phone; nothing is sent anywhere.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm, Alignment.End)) {
                TextButton(onClick = onCancel) { Text("Cancel") }
                Button(enabled = valid, onClick = { onSave(name.trim(), kind) }) { Text("Save place") }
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
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        if (place == null) {
            CiravaStateContainer(modifier = Modifier.padding(innerPadding)) {
                Text("This place no longer exists", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onBack) { Text("Back to places") }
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
            TextButton(onClick = onBack) { Text("Places") }
            Text(place.name, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "${PlaceCopy.scope(place.scope)} · ${PlaceCopy.source(place.source)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text("Spot: ${PlaceCopy.coordinate(place.coordinate)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            place.address?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }

            HorizontalDivider()

            // What this place is to its owner. One Home, School and Work each; the service refuses a second and says which place holds it.
            Text("This place is my…", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                PlaceKind.entries.forEach { k ->
                    FilterChip(selected = place.kind == k, onClick = { if (place.kind != k) onSetKind(k) }, label = { Text(PlaceCopy.kind(k)) }, modifier = Modifier.testTag("place.kind.${k.name}"))
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                isError = name.isNotEmpty() && !Place.isValidName(name),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                Button(enabled = Place.isValidName(name) && name.trim() != place.name, onClick = { onRename(name.trim()) }) { Text("Rename") }
                OutlinedButton(onClick = onMove) { Text("Move on map") }
            }
            OutlinedButton(onClick = onDelete) { Text("Delete place") }
            Text(
                "Deleting removes it from this phone. It was never anywhere else.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(name = "Places · light", showBackground = true)
@Composable
private fun PlacesPreview() {
    val now = Instant.parse("2026-09-16T12:00:00Z")
    val home = Place(PlaceId("p1"), AccountId("acct_me"), PlaceScope.Private, "Home", Coordinate(48.8, 2.3), null, PlaceSource.UserCreated, now, now)
    CiravaTheme {
        PlacesListScreen(PlacesListState(PlaceStoreStatus.Ready, listOf(home)), onBack = {}, onOpen = {}, onOpenMap = {}, onReset = {})
    }
}
