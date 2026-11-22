package com.cirava.app.features.planner

import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.core.design.component.DegradedBanner
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.app.features.place.search.PlaceSearchHost

/**
 * Choosing where a gathering is (docs/adr/0046, §9 of the phase brief).
 *
 * Three ways, because the three correspond to the three `VenueSource` values the model already has and
 * to three different things a person knows: the name of a restaurant, a spot on a map, and a place
 * they have saved. Nothing new is modelled — the picker's whole job is to produce a [Venue], which is
 * already compact, server-owned, SDK-free and never logged.
 *
 * ## What it does not do
 *
 * It does not compute a route, look up a timezone, or save a Cirava place as a side effect. A venue is
 * a label, a coordinate and an optional address; everything else about getting there belongs to the
 * trip flow, which the gathering hands off to later.
 */
@Composable
fun VenuePickerScreen(
    /** Null on a build without place search; the Search tab then says so instead of sitting empty. */
    search: PlaceSearchHost?,
    savedPlaces: List<Place>,
    /** A point the person long-pressed on the map, if they came back with one. */
    pickedPoint: Coordinate?,
    onPickOnMap: () -> Unit,
    onChosen: (Venue) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ui = search?.state?.collectAsStateWithLifecycle()?.value
    // Saveable rather than remembered: choosing a point means leaving this screen for the map, and a
    // person who comes back to the Search tab with their point hidden behind it will think the map
    // did nothing. The point itself lives in the draft; only which tab and what label are local.
    var tabName by rememberSaveable { mutableStateOf((if (pickedPoint != null) VenueTab.Map else VenueTab.Search).name) }
    val tab = VenueTab.valueOf(tabName)
    var pointLabel by rememberSaveable { mutableStateOf("") }

    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.padding(inner).fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = CiravaSpacing.lg).padding(bottom = CiravaSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.venue_picker_cancel)) }
                Text(PlannerVenueCopy.VENUE_TITLE.resolve(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                VenueTab.entries.forEach { option ->
                    val optionLabel = stringResource(option.label)
                    val optionDescription = if (tab == option) stringResource(R.string.venue_picker_tab_chosen, optionLabel) else optionLabel
                    FilterChip(
                        selected = tab == option,
                        onClick = { tabName = option.name },
                        label = { Text(optionLabel) },
                        modifier = Modifier
                            .semantics { contentDescription = optionDescription }
                            .testTag("venue.tab.${option.name}")
                    )
                }
            }

            HorizontalDivider()

            when (tab) {
                VenueTab.Search -> {
                    if (ui == null || !ui.available) {
                        // Said rather than shown as an empty box that cannot answer — the same rule
                        // the place search screen already follows.
                        DegradedBanner(message = PlannerVenueCopy.VENUE_SEARCH_UNAVAILABLE.resolve(), detail = PlannerVenueCopy.VENUE_SEARCH_UNAVAILABLE_DETAIL.resolve())
                    } else {
                        OutlinedTextField(
                            value = ui.query,
                            onValueChange = search!!::onQueryChanged,
                            label = { Text(PlannerVenueCopy.VENUE_SEARCH_LABEL.resolve()) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            modifier = Modifier.fillMaxWidth().testTag("venue.search")
                        )
                        when (val s = ui.search) {
                            PlaceSearchState.Idle -> Text(
                                PlannerVenueCopy.VENUE_SEARCH_HINT.resolve(),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            PlaceSearchState.Searching -> Text(stringResource(R.string.venue_picker_searching), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            is PlaceSearchState.Results -> s.results.forEach { result -> ResultRow(result) { search!!.select(result) } }
                            is PlaceSearchState.Failed -> DegradedBanner(message = PlannerVenueCopy.venueSearchError(s.error).resolve())
                            is PlaceSearchState.Selected -> {
                                val details = s.details
                                Text(details.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("venue.selected"))
                                details.formattedAddress?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                // Attribution is required wherever provider details are shown, and
                                // that obligation does not stop because this is a planner screen.
                                details.attributions.forEach {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Button(
                                    onClick = {
                                        venueOrNull(details.name, details.coordinate, details.formattedAddress, VenueSource.ProviderPlace)?.let(onChosen)
                                    },
                                    modifier = Modifier.fillMaxWidth().testTag("venue.useSelected")
                                ) { Text(PlannerVenueCopy.VENUE_USE.resolve()) }
                                TextButton(onClick = search!!::clearSelection) { Text(stringResource(R.string.venue_picker_choose_a_different_place)) }
                            }
                        }
                    }
                }

                VenueTab.Map -> {
                    Text(PlannerVenueCopy.VENUE_MAP_HINT.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onPickOnMap, modifier = Modifier.fillMaxWidth().testTag("venue.openMap")) { Text(PlannerVenueCopy.VENUE_OPEN_MAP.resolve()) }
                    if (pickedPoint != null) {
                        // A point has no name, so the person gives it one. Required rather than
                        // defaulted to coordinates: "31.5204, 74.3587" is not a place anybody
                        // recognises, and a venue label is what everyone in the circle will read.
                        OutlinedTextField(
                            value = pointLabel,
                            onValueChange = { pointLabel = it.take(Venue.MAX_LABEL_LENGTH) },
                            label = { Text(PlannerVenueCopy.VENUE_POINT_LABEL.resolve()) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("venue.pointLabel")
                        )
                        Button(
                            onClick = { venueOrNull(pointLabel, pickedPoint, null, VenueSource.MapPoint)?.let(onChosen) },
                            enabled = pointLabel.isNotBlank(),
                            modifier = Modifier.fillMaxWidth().testTag("venue.usePoint")
                        ) { Text(PlannerVenueCopy.VENUE_USE.resolve()) }
                    }
                }

                VenueTab.Saved -> {
                    if (savedPlaces.isEmpty()) {
                        Text(PlannerVenueCopy.VENUE_NO_SAVED.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("venue.noSaved"))
                    }
                    savedPlaces.forEach { place ->
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { venueOrNull(place.name, place.coordinate, place.address, VenueSource.SavedPlace)?.let(onChosen) }
                                .padding(vertical = CiravaSpacing.xs)
                                .testTag("venue.saved.${place.id.value}")
                        ) {
                            Text(place.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            // Shown because two saved places can share a name, and the one being
                            // put on an invitation is the one everybody has to find.
                            place.address?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    // The thing somebody would otherwise be surprised by: their own saved places are
                    // theirs, so choosing one copies its label and point into the gathering rather
                    // than sharing the place itself (the Phase 15 decision).
                    Text(PlannerVenueCopy.VENUE_SAVED_NOTE.resolve(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ResultRow(result: PlaceSearchResult, onClick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = CiravaSpacing.xs)
            .testTag("venue.result.${result.ref.value}")
    ) {
        Text(result.primaryText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        result.secondaryText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * A venue, or null when the label is one the model will not accept.
 *
 * The domain's own `require`s are the validation — there is no second set of rules here to drift from
 * them. A blank or over-long label produces nothing rather than a trimmed guess, because a silently
 * altered venue name is a venue nobody chose.
 */
private fun venueOrNull(label: String, coordinate: Coordinate, address: String?, source: VenueSource): Venue? =
    runCatching {
        Venue(
            label = label.trim().take(Venue.MAX_LABEL_LENGTH),
            coordinate = coordinate,
            address = address?.trim()?.take(Venue.MAX_ADDRESS_LENGTH),
            source = source
        )
    }.getOrNull()

enum class VenueTab(@androidx.annotation.StringRes val label: Int) {
    Search(R.string.venue_picker_tab_search),
    Map(R.string.venue_picker_tab_map),
    Saved(R.string.venue_picker_tab_saved)
}

