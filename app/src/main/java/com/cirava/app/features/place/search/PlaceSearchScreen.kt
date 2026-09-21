package com.cirava.app.features.place.search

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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cirava.app.core.design.CiravaElevation
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.CiravaStateContainer
import com.cirava.app.core.design.component.SecureWindow
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceRules
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchQuery
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.features.place.PlaceCopy

/**
 * Find a place by name and keep it as your own. One box, suggestions as you type
 * (after three characters and a short pause — the cost policy is the domain's), one
 * details request when a suggestion is chosen, then a name and a kind to confirm. What
 * is saved is the confirmed name, the coordinate, the address and the provider's id;
 * the suggestion list is gone the moment the screen moves on.
 *
 * On a build without a provider the screen says so and offers the map instead of a
 * box that cannot answer.
 */
@Composable
fun PlaceSearchScreen(
    host: PlaceSearchHost,
    onBack: () -> Unit,
    onOpenMap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by host.state.collectAsStateWithLifecycle()
    SecureWindow()
    DisposableEffect(host) { onDispose { host.cancel() } }
    PlaceSearchContent(
        state = state,
        onBack = onBack,
        onOpenMap = onOpenMap,
        onQueryChanged = host::onQueryChanged,
        onSelect = host::select,
        onClearSelection = host::clearSelection,
        onSave = host::save,
        modifier = modifier
    )
}

/** Pure rendering; tests and previews drive every state without a provider. */
@Composable
fun PlaceSearchContent(
    state: PlaceSearchUi,
    onBack: () -> Unit,
    onOpenMap: () -> Unit,
    onQueryChanged: (String) -> Unit,
    onSelect: (PlaceSearchResult) -> Unit,
    onClearSelection: () -> Unit,
    onSave: (String, PlaceKind) -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("Find a place", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                TextButton(onClick = onOpenMap) { Text("Map") }
            }

            if (!state.available) {
                CiravaStateContainer(modifier = Modifier.fillMaxWidth()) {
                    Text("Place search isn't available on this build", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        "No Maps key was provided when this build was made, so nothing can be looked up. You can still add a place by choosing a spot on the map or saving your position.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(onClick = onOpenMap) { Text("Choose a spot on the map") }
                }
                return@Scaffold
            }

            val selected = state.search as? PlaceSearchState.Selected
            if (selected != null) {
                ConfirmPlace(selected.details, state.saving, onClearSelection, onSave)
                return@Scaffold
            }

            SearchBox(state.query, onQueryChanged)
            when (val s = state.search) {
                PlaceSearchState.Idle -> Text(
                    if (PlaceSearchQuery.normalise(state.query).length < PlaceSearchQuery.MIN_LENGTH) "Type at least ${PlaceSearchQuery.MIN_LENGTH} characters — a school, a street, a shop." else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = CiravaSpacing.lg)
                )
                PlaceSearchState.Searching -> Row(modifier = Modifier.padding(CiravaSpacing.lg), horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.padding(end = CiravaSpacing.xs))
                    Text("Searching…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                is PlaceSearchState.Failed -> Column(modifier = Modifier.padding(CiravaSpacing.lg), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                    Text(PlaceCopy.searchError(s.error), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("search.error"))
                    if (s.error == PlaceSearchError.NoResults) Text("Try a different spelling, or add the town.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                is PlaceSearchState.Results -> LazyColumn(
                    contentPadding = PaddingValues(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    items(s.results, key = { it.ref.value }) { r -> ResultRow(r) { onSelect(r) } }
                    item { PoweredByGoogle(modifier = Modifier.padding(top = CiravaSpacing.sm)) }
                }
                is PlaceSearchState.Selected -> Unit
            }
        }
    }
}

@Composable
private fun SearchBox(query: String, onQueryChanged: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChanged,
        label = { Text("Search") },
        placeholder = { Text("Name or address") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = Modifier.fillMaxWidth().padding(horizontal = CiravaSpacing.lg).testTag("search.query")
    )
}

@Composable
private fun ResultRow(r: PlaceSearchResult, onClick: () -> Unit) {
    val description = r.primaryText + (r.secondaryText?.let { ", $it" } ?: "")
    Surface(
        tonalElevation = CiravaElevation.raised,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).semantics { contentDescription = description }
    ) {
        Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            Text(r.primaryText, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            r.secondaryText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** The details, what will be stored, and the two things to confirm: a name and what this place is. */
@Composable
private fun ConfirmPlace(details: PlaceDetails, saving: Boolean, onClearSelection: () -> Unit, onSave: (String, PlaceKind) -> Unit) {
    var name by rememberSaveable(details.ref.value) { mutableStateOf(details.name.take(Place.MAX_NAME_LENGTH)) }
    var kind by rememberSaveable(details.ref.value) { mutableStateOf(PlaceKind.Custom) }
    val valid = Place.isValidName(name)
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = CiravaSpacing.lg, vertical = CiravaSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
    ) {
        Surface(tonalElevation = CiravaElevation.raised, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(CiravaSpacing.md), verticalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
                Text(details.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("search.selected"))
                details.formattedAddress?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                details.attributions.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                PoweredByGoogle(modifier = Modifier.padding(top = CiravaSpacing.xs))
            }
        }
        HorizontalDivider()
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Name") },
            singleLine = true,
            isError = name.isNotEmpty() && !valid,
            supportingText = { if (name.trim().length > Place.MAX_NAME_LENGTH) Text("Keep it under ${Place.MAX_NAME_LENGTH} characters") },
            modifier = Modifier.fillMaxWidth()
        )
        Text("This place is my…", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.xs)) {
            PlaceKind.entries.forEach { k ->
                FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(PlaceRules.label(k)) }, modifier = Modifier.testTag("search.kind.${k.name}"))
            }
        }
        Text(
            "Stored on this phone, encrypted, private to you: the name, the spot, the address and the provider's place id. Nothing else from the search is kept.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm, Alignment.End)) {
            TextButton(onClick = onClearSelection, enabled = !saving) { Text("Back to search") }
            Button(enabled = valid && !saving, onClick = { onSave(name.trim(), kind) }, modifier = Modifier.testTag("search.save")) { Text(if (saving) "Saving…" else "Save place") }
        }
    }
}
