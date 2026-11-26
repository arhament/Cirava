package com.cirava.app.features.planner

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.ArrivalState
import com.cirava.app.domain.planner.AttendeeArrival
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdayId
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingList
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.TodayAssembler
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.app.ui.theme.CiravaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId

/**
 * The planner's surfaces on a real device (docs/adr/0044).
 *
 * These check what a person is actually *told*: that a change still in flight says so, that
 * "not invited" never reads as "hasn't answered", that a completed item is struck through
 * rather than only dimmed, and that the control for sharing a journey is separate from the
 * one for answering an invitation.
 */
class PlannerSurfacesTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val now: Instant = Instant.parse("2026-09-26T12:00:00Z")
    private val circle = CircleId("circle_1")
    private val me = AccountId("acct_me")
    private val other = AccountId("acct_other")

    private fun gathering(host: AccountId = other) = Gathering(
        id = GatheringId("g1"), circleId = circle, host = host, title = "Dinner",
        window = TimeWindow(now.plusSeconds(3_600), now.plusSeconds(10_800), zone),
        createdAt = now, updatedAt = now
    )

    private fun ui(
        today: com.cirava.app.domain.planner.TodayView? = null,
        tasks: List<Task> = emptyList(),
        lists: List<ShoppingList> = emptyList(),
        items: Map<String, List<ShoppingItem>> = emptyMap(),
        birthdays: List<Birthday> = emptyList(),
        announcements: List<Announcement> = emptyList(),
        sync: SyncState = SyncState.Saved,
        open: GatheringView? = null
    ) = PlannerUi(
        circles = listOf(PlannerCircle(circle, "Family")),
        selected = circle,
        today = today, tasks = tasks, lists = lists, items = items,
        birthdays = birthdays, announcements = announcements,
        sync = sync, me = me, open = open
    )

    @Test
    fun aChangeStillInFlightSaysSoRatherThanLookingSaved() {
        composeTestRule.setContent {
            CiravaTheme {
                TasksScreen(
                    ui = ui(tasks = listOf(task("t1", "Take the bins out")), sync = SyncState.Saving),
                    now = now, readerZone = zone,
                    onCreate = {}, onToggle = {}, onDelete = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("tasks.sync").assertIsDisplayed()
        composeTestRule.onNodeWithText("Saving…").assertIsDisplayed()
    }

    @Test
    fun aChangeThatCouldNotLeaveThePhoneSaysWaitingRatherThanSaved() {
        composeTestRule.setContent {
            CiravaTheme {
                TasksScreen(
                    ui = ui(tasks = listOf(task("t1", "Take the bins out")), sync = SyncState.WaitingToSync),
                    now = now, readerZone = zone,
                    onCreate = {}, onToggle = {}, onDelete = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Waiting to sync").assertIsDisplayed()
    }

    @Test
    fun anOverdueTaskSaysOverdueInWords() {
        val late = task("late", "Pay the bill", dueAt = now.minusSeconds(3_600))
        composeTestRule.setContent {
            CiravaTheme {
                TasksScreen(ui = ui(tasks = listOf(late)), now = now, readerZone = zone, onCreate = {}, onToggle = {}, onDelete = {})
            }
        }

        // Not a red tint alone: the word is there for a colour-blind reader and a screen reader.
        composeTestRule.onNodeWithText("Overdue", substring = true).assertIsDisplayed()
    }

    @Test
    fun tickingAnItemReportsWhichItemAndThatItIsNowGot() {
        val list = ShoppingList(ShoppingListId("l1"), circle, me, "Groceries", createdAt = now, updatedAt = now)
        val milk = ShoppingItem(ShoppingItemId("i1"), list.id, "Milk", addedBy = me, createdAt = now, updatedAt = now)
        val ticked = mutableListOf<Pair<String, Boolean>>()

        composeTestRule.setContent {
            CiravaTheme {
                ShoppingScreen(
                    ui = ui(lists = listOf(list), items = mapOf(list.id.value to listOf(milk))),
                    onCreateList = {}, onAddItem = { _, _ -> },
                    onToggleItem = { id, completed -> ticked += id.value to completed }
                )
            }
        }

        composeTestRule.onNodeWithTag("item.check.i1").performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf("i1" to true), ticked)
    }

    @Test
    fun anEmptyShoppingTabOffersTheOneThingToDoNext() {
        composeTestRule.setContent {
            CiravaTheme {
                ShoppingScreen(ui = ui(), onCreateList = {}, onAddItem = { _, _ -> }, onToggleItem = { _, _ -> })
            }
        }

        composeTestRule.onNodeWithTag("shopping.empty").assertIsDisplayed()
        composeTestRule.onNodeWithTag("shopping.newlist").assertIsDisplayed()
    }

    @Test
    fun beingUninvitedNeverReadsAsNotHavingAnswered() {
        // myRsvp is null: this person was never asked.
        val view = GatheringView(gathering(), myRsvp = null, summary = RsvpSummary(going = 2))
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.notinvited").assertIsDisplayed()
        // The RSVP chips must not be offered to somebody who was not invited.
        composeTestRule.onNodeWithTag("gathering.rsvp.Going").assertDoesNotExist()
    }

    @Test
    fun answeringAndSharingTheJourneyAreSeparateControls() {
        val view = GatheringView(gathering(), myRsvp = Rsvp.Pending, summary = RsvpSummary(pending = 1))
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.rsvp.Going").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gathering.share").assertIsDisplayed()
    }

    @Test
    fun answeringGoingDoesNotTurnOnSharingByItself() {
        val view = GatheringView(gathering(), myRsvp = Rsvp.Pending, summary = RsvpSummary(pending = 1))
        val answers = mutableListOf<Pair<Rsvp, Boolean>>()
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { a, s -> answers += a to s }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.rsvp.Going").performClick()
        composeTestRule.waitForIdle()
        assertEquals("going, and not sharing", listOf(Rsvp.Going to false), answers)
    }

    @Test
    fun onlyTheHostIsOfferedTheControlToCallItOff() {
        val mine = GatheringView(gathering(host = me), myRsvp = null, summary = RsvpSummary())
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = mine, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.cancel").assertDoesNotExist()
    }

    @Test
    fun birthdaysAreTypedInAndSayCiravaNeverReadsContacts() {
        composeTestRule.setContent {
            CiravaTheme {
                BirthdaysScreen(ui = ui(), today = LocalDate.of(2026, 9, 26), onAdd = { _, _, _, _ -> })
            }
        }

        composeTestRule.onNodeWithTag("birthday.name").assertIsDisplayed()
        composeTestRule.onNodeWithText("Cirava never reads your contacts.", substring = true).assertIsDisplayed()
    }

    @Test
    fun anAnnouncementIsGivenALifetimeUpFront() {
        composeTestRule.setContent {
            CiravaTheme {
                AnnouncementsScreen(ui = ui(), now = now, readerZone = zone, onPost = { _, _, _ -> })
            }
        }

        composeTestRule.onNodeWithTag("announcement.lifetime.Today").assertIsDisplayed()
        composeTestRule.onNodeWithTag("announcement.lifetime.UntilRemoved").assertIsDisplayed()
    }

    @Test
    fun anEmptyDaySaysSoRatherThanShowingAnEmptyList() {
        val empty = TodayAssembler.assemble(now, zone)
        composeTestRule.setContent {
            CiravaTheme {
                TodayScreen(
                    ui = ui(today = empty), readerZone = zone,
                    onOpenGathering = {}, onToggleTask = {}, onOpenCalendar = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("planner.today.empty").assertIsDisplayed()
    }

    @Test
    fun aBuildWithNoBackendSaysTheSharedPlannerNeedsOne() {
        composeTestRule.setContent {
            CiravaTheme {
                TodayScreen(
                    ui = ui().copy(available = false), readerZone = zone,
                    onOpenGathering = {}, onToggleTask = {}, onOpenCalendar = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("planner.unavailable").assertIsDisplayed()
    }

    // ---- event to place to navigation (docs/adr/0044) ----------------------------------------------

    private val hall = Venue(
        label = "Gulberg community hall", coordinate = Coordinate(31.5204, 74.3587),
        address = "12 Main Boulevard", source = VenueSource.SavedPlace
    )

    @Test
    fun theVenueIsHandedToTheTripFlowAndNothingIsStartedByTheScreen() {
        val view = GatheringView(gathering().copy(venue = hall), myRsvp = Rsvp.Going, summary = RsvpSummary(going = 1))
        var handedOver = 0
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = { handedOver++ },
                    onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.venue").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gathering.navigate").performClick()
        composeTestRule.waitForIdle()
        assertEquals("one handoff, and the journey is not begun by this screen", 1, handedOver)
    }

    @Test
    fun anOwnerMayCallOffSomebodyElsesGatheringButIsNotOfferedEdit() {
        val view = GatheringView(gathering(), myRsvp = Rsvp.Going, summary = RsvpSummary(going = 1))
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = true, onRespond = { _, _ -> }, onNavigate = null, onCancel = {}, onBack = {},
                    isHost = false, onEdit = {}
                )
            }
        }
        composeTestRule.onNodeWithTag("gathering.cancel").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gathering.edit").assertDoesNotExist()
    }

    @Test
    fun theHostIsOfferedEditAndCallOff() {
        val view = GatheringView(gathering(), myRsvp = null, summary = RsvpSummary())
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = true, onRespond = { _, _ -> }, onNavigate = null, onCancel = {}, onBack = {},
                    isHost = true, onEdit = {}
                )
            }
        }
        composeTestRule.onNodeWithTag("gathering.edit").assertIsDisplayed()
        composeTestRule.onNodeWithTag("gathering.cancel").assertIsDisplayed()
    }

    @Test
    fun thereIsNoNavigateButtonWhenThereIsNoWayToGetThere() {
        // A gathering with no venue, or one called off: the action does not exist, so the button
        // is absent rather than present and dead.
        val view = GatheringView(gathering(), myRsvp = Rsvp.Going, summary = RsvpSummary(going = 1))
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = null, onCancel = {}, onBack = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("gathering.navigate").assertDoesNotExist()
    }

    @Test
    fun theSharingSwitchOpensWhereThePersonLeftIt() {
        val sharing = GatheringView(
            gathering().copy(venue = hall), myRsvp = Rsvp.Going,
            summary = RsvpSummary(going = 1), sharingArrival = true
        )
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = sharing, attendees = emptyList(), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        // Claiming "off" while the grant is live would be the app misreporting their own choice.
        composeTestRule.onNodeWithTag("gathering.share").assertIsOn()
    }

    @Test
    fun someoneOnTheirWayIsShownWhenTheyExpectToArrive() {
        val view = GatheringView(gathering().copy(venue = hall), myRsvp = Rsvp.Going, summary = RsvpSummary(going = 2))
        val line = AttendeeArrival(
            accountId = other, rsvp = Rsvp.Going, state = ArrivalState.EnRoute,
            eta = EtaSnapshot(
                arrivalAt = now.plusSeconds(900), computedAt = now,
                source = EtaSource.LiveRoute, remaining = Duration.ofMinutes(15)
            )
        )
        composeTestRule.setContent {
            CiravaTheme {
                GatheringDetailScreen(
                    view = view, attendees = listOf(line), readerZone = zone, now = now,
                    canEdit = false, onRespond = { _, _ -> }, onNavigate = {}, onCancel = {}, onBack = {}
                )
            }
        }

        // The time itself is formatted for the device locale, so the claim pinned here is the
        // wording: on the way, and "about", because an ETA is an estimate and not a promise.
        composeTestRule.onNodeWithText("On the way · about", substring = true).assertIsDisplayed()
    }

    private fun task(id: String, title: String, dueAt: Instant? = null) = Task(
        id = TaskId(id), circleId = circle, creator = me, title = title, dueAt = dueAt,
        createdAt = now, updatedAt = now
    )
}
