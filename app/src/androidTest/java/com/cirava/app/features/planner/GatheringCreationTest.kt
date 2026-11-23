package com.cirava.app.features.planner

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.place.Place
import com.cirava.app.domain.place.PlaceId
import com.cirava.app.domain.place.PlaceKind
import com.cirava.app.domain.place.PlaceScope
import com.cirava.app.domain.place.PlaceSource
import com.cirava.app.domain.place.search.PlaceDetails
import com.cirava.app.domain.place.search.PlaceSearchError
import com.cirava.app.domain.place.search.PlaceSearchResult
import com.cirava.app.domain.place.search.PlaceSearchState
import com.cirava.app.domain.place.search.ProviderPlaceRef
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.app.features.place.search.PlaceSearchHost
import com.cirava.app.features.place.search.PlaceSearchUi
import com.cirava.app.ui.theme.CiravaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Creating a gathering, and choosing where it is, on a real Compose runtime (docs/adr/0046).
 *
 * The audit found `createGathering` wired from the gateway through the view model with tests on
 * both, and no screen anywhere that called any of it — so these are the first tests of the part a
 * person actually touches.
 *
 * What they check is what is easy to get wrong without noticing: that the window handed back is the
 * one the screen showed, in the reader's own zone rather than the build machine's; that an all-day
 * gathering has no end rather than a pretend one; that a map point cannot become a venue until
 * somebody has named it; and that a build with no place provider says so instead of offering a
 * search box that cannot answer.
 */
class GatheringCreationTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    // Deliberately not the device's zone. A window built from the machine's default would pass here
    // and be hours out for the person who planned it.
    private val zone: ZoneId = ZoneId.of("Asia/Karachi")
    private val today: LocalDate = LocalDate.of(2026, 10, 3)
    /** Ten in the morning on [today], so this evening is still ahead and is the default. */
    private val now: Instant = today.atTime(10, 0).atZone(zone).toInstant()
    private val point = Coordinate(31.5204, 74.3587)

    private val venue = Venue("Dera Restaurant", point, "12 Gulberg Main Boulevard, Lahore", VenueSource.ProviderPlace)

    private data class Created(
        val title: String,
        val startsAt: Instant,
        val endsAt: Instant?,
        val allDay: Boolean,
        val invite: List<String>
    )

    private fun savedPlace(name: String, address: String?) = Place(
        id = PlaceId("place_1"), owner = AccountId("acct_me"), scope = PlaceScope.Private,
        name = name, coordinate = point, address = address, source = PlaceSource.UserCreated,
        createdAt = Instant.parse("2026-09-01T00:00:00Z"), updatedAt = Instant.parse("2026-09-01T00:00:00Z"),
        kind = PlaceKind.Custom
    )

    /** A test-only search host: no provider, no key, and a fixed answer for one query. */
    private class SearchHost(available: Boolean = true) : PlaceSearchHost {
        val ui = MutableStateFlow(
            PlaceSearchUi("", PlaceSearchState.Idle, available = available, saving = false, message = null, created = null)
        )
        override val state: StateFlow<PlaceSearchUi> = ui
        override fun onQueryChanged(text: String) {
            ui.value = ui.value.copy(
                query = text,
                search = if (text.length >= 3) {
                    PlaceSearchState.Results(
                        text,
                        listOf(PlaceSearchResult(ProviderPlaceRef("ChIJ-test"), "Dera Restaurant", "Gulberg, Lahore"))
                    )
                } else {
                    PlaceSearchState.Idle
                }
            )
        }
        override fun select(result: PlaceSearchResult) {
            ui.value = ui.value.copy(
                search = PlaceSearchState.Selected(
                    PlaceDetails(
                        result.ref, "Dera Restaurant", Coordinate(31.5204, 74.3587),
                        "12 Gulberg Main Boulevard, Lahore", listOf("Listing by Example")
                    )
                )
            )
        }
        override fun clearSelection() { ui.value = ui.value.copy(query = "", search = PlaceSearchState.Idle) }
        override fun save(name: String, kind: PlaceKind) = Unit
        override fun cancel() = Unit
        override fun clearMessage() = Unit
        override fun consumeCreated() = Unit
    }

    private fun create(
        circleName: String? = "Family",
        startingVenue: Venue? = null,
        invitable: List<Pair<String, String>> = emptyList(),
        busy: Boolean = false,
        onPickVenue: () -> Unit = {},
        onClearVenue: () -> Unit = {},
        is24Hour: Boolean = false,
        onCreate: (Created) -> Unit = {}
    ) {
        composeTestRule.setContent {
            CiravaTheme {
                CreateGatheringScreen(
                    circleName = circleName,
                    venue = startingVenue,
                    invitable = invitable,
                    busy = busy,
                    onPickVenue = onPickVenue,
                    onClearVenue = onClearVenue,
                    onCreate = { title, start, end, allDay, invite ->
                        onCreate(Created(title, start, end, allDay, invite))
                    },
                    onCancel = {},
                    zone = zone,
                    now = now,
                    is24Hour = is24Hour
                )
            }
        }
    }

    // ---- the create screen -------------------------------------------------------------------------

    @Test
    fun withoutACircle_thereIsNothingToCreateIn_andTheScreenSaysSoRatherThanFailingOnSave() {
        create(circleName = null)
        composeTestRule.onNodeWithText("Choose a circle first — a gathering belongs to one.").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gatheringCreate.save").assertIsNotEnabled()
    }

    @Test
    fun withoutAName_theScreenNamesTheOneThingMissing() {
        create()
        composeTestRule.onNodeWithText("Give it a name, so everyone knows what it is.").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gatheringCreate.save").assertIsNotEnabled()
    }

    @Test
    fun aTimedGathering_handsBackTheWindowTheScreenShowed_inTheReadersOwnZone() {
        var created: Created? = null
        create(onCreate = { created = it })
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Dinner")
        composeTestRule.onNodeWithTag("gatheringCreate.save").performClick()

        val result = requireNotNull(created)
        assertEquals("Dinner", result.title)
        // 19:00 on 3 October in Karachi is 14:00 UTC — not 19:00 UTC, and not 19:00 wherever this
        // test happens to be running.
        assertEquals(Instant.parse("2026-10-03T14:00:00Z"), result.startsAt)
        assertEquals(Instant.parse("2026-10-03T15:00:00Z"), result.endsAt)
        assertEquals(false, result.allDay)
        assertEquals(emptyList<String>(), result.invite)
    }

    @Test
    fun steppingTheDate_andChoosingAMInThePicker_movesTheWindowThatIsHandedBack() {
        var created: Created? = null
        create(onCreate = { created = it })
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Dinner")
        composeTestRule.onNodeWithTag("gatheringCreate.dateForward").performClick()
        // The time is a real clock with an explicit AM/PM on a 12-hour phone: 7:00 PM becomes 7:00 AM.
        composeTestRule.onNodeWithText("7:00 PM").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gatheringCreate.time").performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.timePicker").assertIsDisplayed()
        composeTestRule.onNodeWithText("AM").performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.timeConfirm").performClick()
        composeTestRule.onNodeWithText("7:00 AM").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gatheringCreate.save").performClick()

        // 07:00 on 4 October in Karachi.
        assertEquals(Instant.parse("2026-10-04T02:00:00Z"), requireNotNull(created).startsAt)
    }

    @Test
    fun aPhoneOnA24HourClock_showsTheTimeThatWay() {
        create(is24Hour = true)
        composeTestRule.onNodeWithText("19:00").assertIsDisplayed()
    }

    @Test
    fun aTimeThatHasAlreadyPassed_isRefusedBeforeSaving_withTheReason() {
        create()
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Breakfast")
        // 7:00 AM today, when it is already ten.
        composeTestRule.onNodeWithTag("gatheringCreate.time").performClick()
        composeTestRule.onNodeWithText("AM").performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.timeConfirm").performClick()
        composeTestRule.onNodeWithText("That time has already passed. Pick a later one.").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gatheringCreate.save").assertIsNotEnabled()
    }

    @Test
    fun theDateCannotBeSteppedIntoThePast() {
        // A gathering yesterday is not something anybody means to create, so the control is disabled
        // rather than offered and then refused by the server.
        create()
        composeTestRule.onNodeWithTag("gatheringCreate.dateBack").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("gatheringCreate.dateForward").performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.dateBack").assertIsDisplayed()
    }

    @Test
    fun everyStepperSaysWhatItDoes_ratherThanOnlyShowingAGlyph() {
        create()
        listOf("Earlier day", "Later day", "Date Oct 3, 2026", "Time 7:00 PM").forEach {
            composeTestRule.onNodeWithContentDescription(it, substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun anAllDayGathering_hasNoEndRatherThanAPretendOne_andHidesTheTime() {
        var created: Created? = null
        create(onCreate = { created = it })
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Eid")
        composeTestRule.onNodeWithTag("gatheringCreate.allDay").assertIsOff().performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.time").assertDoesNotExist()
        composeTestRule.onNodeWithTag("gatheringCreate.save").performClick()

        val result = requireNotNull(created)
        // Midnight on the 3rd in Karachi, which is the evening of the 2nd in UTC.
        assertEquals(Instant.parse("2026-10-02T19:00:00Z"), result.startsAt)
        assertNull(result.endsAt)
        assertEquals(true, result.allDay)
    }

    @Test
    fun withNoVenue_theScreenSaysThatIsFine_andNamesTheOneThingItCosts() {
        create()
        composeTestRule
            .onNodeWithText("No venue yet. A gathering works without one — it just can't offer directions.")
            .assertIsDisplayed()
        composeTestRule.onNodeWithText("With a venue, everyone invited gets a Navigate button.").assertIsDisplayed()
    }

    @Test
    fun aChosenVenueIsShownWithItsAddress_andCanBeTakenBackOff() {
        var cleared = false
        create(startingVenue = venue, onClearVenue = { cleared = true })
        composeTestRule.onNodeWithTag("gatheringCreate.venue").assertIsDisplayed()
        composeTestRule.onNodeWithText("12 Gulberg Main Boulevard, Lahore").assertIsDisplayed()
        composeTestRule.onNodeWithText("Remove").performClick()
        assertEquals(true, cleared)
    }

    @Test
    fun aCreateAlreadyInFlight_cannotBeSentTwice() {
        create(busy = true)
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Dinner")
        composeTestRule.onNodeWithTag("gatheringCreate.save").assertIsNotEnabled()
    }

    @Test
    fun invitingSomebody_handsBackOnlyTheirIdentifier_andTheSwitchIsLabelledByName() {
        var created: Created? = null
        create(invitable = listOf("acct_sara" to "Sara"), onCreate = { created = it })
        composeTestRule.onNodeWithTag("gatheringCreate.title").performTextInput("Dinner")
        composeTestRule.onNodeWithContentDescription("Invite Sara").performClick()
        composeTestRule.onNodeWithTag("gatheringCreate.save").performClick()
        assertEquals(listOf("acct_sara"), requireNotNull(created).invite)
    }

    // ---- the venue picker --------------------------------------------------------------------------

    private fun picker(
        search: PlaceSearchHost? = SearchHost(),
        savedPlaces: List<Place> = emptyList(),
        pickedPoint: Coordinate? = null,
        onPickOnMap: () -> Unit = {},
        onChosen: (Venue) -> Unit = {}
    ) {
        composeTestRule.setContent {
            CiravaTheme {
                VenuePickerScreen(
                    search = search,
                    savedPlaces = savedPlaces,
                    pickedPoint = pickedPoint,
                    onPickOnMap = onPickOnMap,
                    onChosen = onChosen,
                    onCancel = {}
                )
            }
        }
    }

    @Test
    fun withoutAPlaceProvider_thePickerSaysSo_andTheMapAndSavedPlacesStillWork() {
        picker(search = null, savedPlaces = listOf(savedPlace("Home", null)))
        composeTestRule.onNodeWithText("Place search isn't available on this build").assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.search").assertDoesNotExist()
        composeTestRule.onNodeWithTag("venue.tab.Map").performClick()
        composeTestRule.onNodeWithTag("venue.openMap").assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.tab.Saved").performClick()
        composeTestRule.onNodeWithTag("venue.saved.place_1").assertIsDisplayed()
    }

    @Test
    fun aProviderThatIsConfiguredButRefuses_saysSoWithoutNamingTheProvider() {
        val host = SearchHost()
        picker(search = host)
        host.ui.value = host.ui.value.copy(search = PlaceSearchState.Failed(PlaceSearchError.QuotaExceeded))
        composeTestRule
            .onNodeWithText("Search isn't available right now. Try the map or a saved place.")
            .assertIsDisplayed()
    }

    @Test
    fun searchingAndChoosing_showsTheAttribution_andProducesAProviderVenueWithItsAddress() {
        var chosen: Venue? = null
        picker(onChosen = { chosen = it })
        composeTestRule.onNodeWithTag("venue.search").performTextInput("Der")
        composeTestRule.onNodeWithTag("venue.result.ChIJ-test").performClick()
        composeTestRule.onNodeWithTag("venue.selected").assertIsDisplayed()
        // The attribution obligation does not stop because this is a planner screen.
        composeTestRule.onNodeWithText("Listing by Example").assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.useSelected").performClick()

        val result = requireNotNull(chosen)
        assertEquals("Dera Restaurant", result.label)
        assertEquals("12 Gulberg Main Boulevard, Lahore", result.address)
        assertEquals(VenueSource.ProviderPlace, result.source)
    }

    @Test
    fun aMapPointCannotBecomeAVenueUntilSomebodyHasNamedIt() {
        var chosen: Venue? = null
        picker(pickedPoint = point, onChosen = { chosen = it })
        // Coming back from the map lands on the tab the point belongs to, not on Search.
        composeTestRule.onNodeWithTag("venue.pointLabel").assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.usePoint").assertIsNotEnabled()
        assertNull(chosen)

        composeTestRule.onNodeWithTag("venue.pointLabel").performTextInput("The park by the canal")
        composeTestRule.onNodeWithTag("venue.usePoint").performClick()
        val result = requireNotNull(chosen)
        assertEquals("The park by the canal", result.label)
        assertEquals(VenueSource.MapPoint, result.source)
        // A point has no address, and one is not invented from its coordinates.
        assertNull(result.address)
    }

    @Test
    fun theMapTabExplainsTheGestureBeforeSendingSomebodyToTheMap() {
        var opened = false
        picker(onPickOnMap = { opened = true })
        composeTestRule.onNodeWithTag("venue.tab.Map").performClick()
        composeTestRule
            .onNodeWithText("Open the map and press and hold where the gathering is.")
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.openMap").performClick()
        assertEquals(true, opened)
    }

    @Test
    fun choosingASavedPlace_copiesItsNameAndAddress_andTheScreenSaysItStaysPrivate() {
        var chosen: Venue? = null
        picker(savedPlaces = listOf(savedPlace("Nani's house", "7 Model Town, Lahore")), onChosen = { chosen = it })
        composeTestRule.onNodeWithTag("venue.tab.Saved").performClick()
        composeTestRule
            .onNodeWithText("Your saved places stay private. Choosing one copies its name and position into the gathering.")
            .assertIsDisplayed()
        // The address is shown because two saved places can share a name, and the one going on the
        // invitation is the one everybody has to find.
        composeTestRule.onNodeWithText("7 Model Town, Lahore").assertIsDisplayed()
        composeTestRule.onNodeWithTag("venue.saved.place_1").performClick()

        val result = requireNotNull(chosen)
        assertEquals("Nani's house", result.label)
        assertEquals("7 Model Town, Lahore", result.address)
        assertEquals(VenueSource.SavedPlace, result.source)
    }

    @Test
    fun withNoSavedPlaces_theTabSaysSoRatherThanShowingAnEmptyList() {
        picker()
        composeTestRule.onNodeWithTag("venue.tab.Saved").performClick()
        composeTestRule.onNodeWithTag("venue.noSaved").assertIsDisplayed()
    }

    @Test
    fun noPartOfThePickerPutsACoordinateOnTheScreen() {
        // A venue's point is never read out as numbers: it is not a name, and it is the one part of a
        // venue that is a location rather than a label.
        picker(pickedPoint = point, savedPlaces = listOf(savedPlace("Home", "1 Test Street")))
        listOf("31.52", "74.35").forEach {
            composeTestRule.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
        composeTestRule.onNodeWithTag("venue.tab.Saved").performClick()
        listOf("31.52", "74.35").forEach {
            composeTestRule.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
    }
}
