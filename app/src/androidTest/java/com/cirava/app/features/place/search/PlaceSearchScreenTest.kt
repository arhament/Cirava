package com.cirava.app.features.place.search

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.domain.place.search.ProviderPlaceRef
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * The search screen's states on a real Compose runtime, driven by a TEST-ONLY host
 * (no provider, no key): results are listed with Google's attribution, choosing one
 * shows the details and the kind choice, saving hands back the confirmed name and
 * kind, and every error has words. What this cannot prove — a real suggestion from
 * a real key — is the keyed device validation in TESTING.md.
 */
class PlaceSearchScreenTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private class Host : PlaceSearchHost {
        val ui = MutableStateFlow(PlaceSearchUi("", PlaceSearchState.Idle, available = true, saving = false, message = null, created = null))
        override val state: StateFlow<PlaceSearchUi> = ui
        val saved = mutableListOf<Pair<String, PlaceKind>>()
        override fun onQueryChanged(text: String) {
            ui.value = ui.value.copy(query = text, search = if (text.length >= 3) PlaceSearchState.Results(text, listOf(PlaceSearchResult(ProviderPlaceRef("ChIJ-test"), "Test School", "Testville"))) else PlaceSearchState.Idle)
        }
        override fun select(result: PlaceSearchResult) {
            ui.value = ui.value.copy(search = PlaceSearchState.Selected(PlaceDetails(result.ref, "Test School", Coordinate(48.86, 2.38), "1 Test Street, Testville", listOf("Listing by Example"))))
        }
        override fun clearSelection() { ui.value = ui.value.copy(query = "", search = PlaceSearchState.Idle) }
        override fun save(name: String, kind: PlaceKind) { saved += name to kind }
        override fun cancel() {}
        override fun clearMessage() {}
        override fun consumeCreated() {}
    }

    @Test
    fun typing_lists_results_with_attribution_selecting_shows_details_and_saving_returns_the_confirmed_kind() {
        val host = Host()
        composeTestRule.setContent { CiravaTheme { PlaceSearchScreen(host = host, onBack = {}, onOpenMap = {}) } }
        composeTestRule.onNodeWithText("Type at least 3 characters — a school, a street, a shop.").assertIsDisplayed()
        composeTestRule.onNodeWithTag("search.query").performTextInput("Tes")
        composeTestRule.onNodeWithContentDescription("Test School, Testville").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Powered by Google").assertIsDisplayed()

        composeTestRule.onNodeWithContentDescription("Test School, Testville").performClick()
        composeTestRule.onNodeWithTag("search.selected").assertIsDisplayed()
        composeTestRule.onNodeWithText("1 Test Street, Testville").assertIsDisplayed()
        composeTestRule.onNodeWithText("Listing by Example").assertIsDisplayed()
        composeTestRule.onNodeWithTag("search.kind.School").performClick()
        composeTestRule.onNodeWithTag("search.save").performClick()
        assertEquals(listOf("Test School" to PlaceKind.School), host.saved)
    }

    @Test
    fun errors_have_words_and_saving_disables_the_button() {
        val host = Host()
        composeTestRule.setContent { CiravaTheme { PlaceSearchScreen(host = host, onBack = {}, onOpenMap = {}) } }
        host.ui.value = host.ui.value.copy(query = "Nowhere", search = PlaceSearchState.Failed(PlaceSearchError.NoNetwork))
        composeTestRule.onNodeWithText("You're offline. Saved places still work; search needs a connection.").assertIsDisplayed()
        host.ui.value = host.ui.value.copy(search = PlaceSearchState.Failed(PlaceSearchError.NoResults))
        composeTestRule.onNodeWithText("No places match that.").assertIsDisplayed()
        host.select(PlaceSearchResult(ProviderPlaceRef("ChIJ-test"), "Test School", null))
        host.ui.value = host.ui.value.copy(saving = true)
        composeTestRule.onNodeWithText("Saving…").assertIsNotEnabled()
    }

    @Test
    fun withoutAProvider_theScreenSaysSoAndOffersTheMap() {
        val host = Host().apply { ui.value = ui.value.copy(available = false) }
        var openedMap = false
        composeTestRule.setContent { CiravaTheme { PlaceSearchScreen(host = host, onBack = {}, onOpenMap = { openedMap = true }) } }
        composeTestRule.onNodeWithText("Place search isn't available on this build").assertIsDisplayed()
        composeTestRule.onNodeWithText("Choose a spot on the map").performClick()
        assertEquals(true, openedMap)
    }
}
