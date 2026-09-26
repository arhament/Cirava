package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.navigation.DestinationSource
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.NavigationDestination
import com.cirava.app.domain.navigation.TripState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneOffset

/**
 * The planner's domain rules (docs/adr/0044): what is derived rather than stored, what is
 * idempotent because families tap the same button twice, and what Cirava refuses to infer.
 */
class PlannerDomainTest {

    private val now = Instant.parse("2026-09-26T12:00:00Z")
    private val circle = CircleId("circle_1")
    private val host = AccountId("acct_host")
    private val guest = AccountId("acct_guest")
    private val gatheringId = GatheringId("gathering_1")

    private fun window(startOffset: Long, endOffset: Long? = 7_200) = TimeWindow(
        startsAt = now.plusSeconds(startOffset),
        endsAt = endOffset?.let { now.plusSeconds(startOffset + it) },
        zone = ZoneOffset.UTC
    )

    private fun gathering(
        window: TimeWindow = window(3_600),
        cancelled: Boolean = false
    ) = Gathering(
        id = gatheringId, circleId = circle, host = host, title = "Dinner", window = window,
        lifecycle = if (cancelled) GatheringLifecycle.Cancelled else GatheringLifecycle.Scheduled,
        createdAt = now.minusSeconds(600), updatedAt = now.minusSeconds(600),
        cancelledAt = if (cancelled) now.minusSeconds(60) else null
    )

    // ---- gathering phase is derived, never stored ---------------------------------------------------

    @Test
    fun `a gathering's phase comes from its times, so it cannot drift`() {
        assertEquals(GatheringPhase.Upcoming, gathering(window(3_600)).phaseAt(now))
        assertEquals(GatheringPhase.Happening, gathering(window(-600)).phaseAt(now))
        assertEquals(GatheringPhase.Finished, gathering(window(-10_000)).phaseAt(now))
    }

    @Test
    fun `a cancelled gathering is never happening, whatever the clock says`() {
        assertEquals(GatheringPhase.Cancelled, gathering(window(-600), cancelled = true).phaseAt(now))
    }

    @Test
    fun `an open-ended gathering stops claiming to be on after a few hours`() {
        val open = window(-600, endOffset = null)
        assertTrue("it started ten minutes ago", open.isHappeningAt(now))
        assertFalse(
            "drinks at 8 should not still be 'happening' the next morning",
            open.isHappeningAt(now.plus(TimeWindow.OPEN_ENDED_GRACE).plusSeconds(60))
        )
    }

    @Test
    fun `a gathering cannot end before it starts`() {
        val boom = runCatching {
            TimeWindow(startsAt = now, endsAt = now.minusSeconds(1), zone = ZoneOffset.UTC)
        }
        assertTrue(boom.isFailure)
    }

    @Test
    fun `cancellation records when, or it is not a cancellation`() {
        val boom = runCatching { gathering().copy(lifecycle = GatheringLifecycle.Cancelled) }
        assertTrue("a cancelled gathering must say when", boom.isFailure)
    }

    @Test
    fun `a gathering keeps the zone it was scheduled in`() {
        val kabul = TimeWindow(
            startsAt = now, endsAt = now.plusSeconds(3_600), zone = java.time.ZoneId.of("Asia/Kabul")
        )
        // The zone travels with the event; a host who flies away has not moved the dinner.
        assertEquals(java.time.ZoneId.of("Asia/Kabul"), kabul.zone)
        assertEquals(16, kabul.start().hour)
        assertEquals(30, kabul.start().minute)
    }

    @Test
    fun `a venue and a title never reach a log`() {
        val venue = Venue("Mum's house", Coordinate(31.52, 74.35), "12 Example Street", VenueSource.MapPoint)
        val printed = gathering().copy(venue = venue).toString() + venue.toString()

        for (secret in listOf("Mum's house", "Dinner", "Example Street", "31.5", "74.3")) {
            assertFalse("a log line must not carry $secret: $printed", printed.contains(secret))
        }
    }

    // ---- RSVP: absence means not invited ------------------------------------------------------------

    @Test
    fun `pending is a real answer, distinct from not being invited`() {
        val invited = Attendee(gatheringId, guest, invitedAt = now.minusSeconds(60))
        assertEquals(Rsvp.Pending, invited.rsvp)
        assertFalse(invited.rsvp.hasAnswered)
        // There is simply no Attendee for someone uninvited; the summary counts only rows.
        assertEquals(0, RsvpSummary.of(emptyList()).invited)
    }

    @Test
    fun `answering records when, and changing one's mind is allowed`() {
        val invited = Attendee(gatheringId, guest, invitedAt = now.minusSeconds(600))

        val going = invited.respond(Rsvp.Going, now)
        assertEquals(Rsvp.Going, going.rsvp)
        assertEquals(now, going.respondedAt)

        val changed = going.respond(Rsvp.Declined, now.plusSeconds(60))
        assertEquals(Rsvp.Declined, changed.rsvp)
        assertEquals("only the latest answer is kept", now.plusSeconds(60), changed.respondedAt)
    }

    @Test
    fun `an answer cannot precede its invitation`() {
        val boom = runCatching {
            Attendee(gatheringId, guest, invitedAt = now, rsvp = Rsvp.Going, respondedAt = now.minusSeconds(1))
        }
        assertTrue(boom.isFailure)
    }

    @Test
    fun `a summary counts every answer and separates intent from headcount`() {
        val attendees = listOf(
            Attendee(gatheringId, AccountId("a"), now, Rsvp.Going, now),
            Attendee(gatheringId, AccountId("b"), now, Rsvp.Going, now),
            Attendee(gatheringId, AccountId("c"), now, Rsvp.Maybe, now),
            Attendee(gatheringId, AccountId("d"), now, Rsvp.Declined, now),
            Attendee(gatheringId, AccountId("e"), now)
        )

        val summary = RsvpSummary.of(attendees)

        assertEquals(RsvpSummary(going = 2, maybe = 1, declined = 1, pending = 1), summary)
        assertEquals(5, summary.invited)
        assertEquals("maybe counts as intending to come", 3, summary.attending)
    }

    // ---- arrival: the distinctions are the point ----------------------------------------------------

    private val eta = EtaSnapshot(
        arrivalAt = now.plusSeconds(600), computedAt = now, source = EtaSource.LiveRoute, remaining = Duration.ofMinutes(10)
    )

    @Test
    fun `an unauthorized viewer is told not sharing, never not coming`() {
        val line = ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = false, tripState = TripState.Active, eta = eta)

        assertEquals(ArrivalState.NotSharing, line.state)
        assertNull("an unauthorized viewer gets no ETA at all", line.eta)
    }

    @Test
    fun `a missing trip reads as not started, not as a problem`() {
        val line = ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = true, tripState = null)
        assertEquals(ArrivalState.NotStarted, line.state)
    }

    @Test
    fun `a stale eta is a gap in knowledge, not a prediction`() {
        val line = ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = true, tripState = TripState.Active, eta = eta, etaFreshEnough = false)

        assertEquals(ArrivalState.Unavailable, line.state)
        assertNull(line.eta)
    }

    @Test
    fun `a live trip with a fresh eta is the only thing that reads as en route`() {
        val line = ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = true, tripState = TripState.Active, eta = eta)

        assertEquals(ArrivalState.EnRoute, line.state)
        assertEquals(eta, line.eta)
    }

    @Test
    fun `a completed trip reads as arrived, and an abandoned one does not`() {
        assertEquals(
            ArrivalState.Arrived,
            ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = true, tripState = TripState.Completed).state
        )
        assertEquals(
            "a trip that fell over is not an arrival and not a verdict",
            ArrivalState.NotStarted,
            ArrivalVisibility.resolve(guest, Rsvp.Going, authorized = true, tripState = TripState.Abandoned).state
        )
    }

    @Test
    fun `an eta cannot be attached to someone who is not on their way`() {
        val boom = runCatching { AttendeeArrival(guest, Rsvp.Going, ArrivalState.NotStarted, eta) }
        assertTrue(boom.isFailure)
    }

    // ---- grants -------------------------------------------------------------------------------------

    private fun grant(state: GatheringGrantState = GatheringGrantState.Granted, expiresAt: Instant? = null) =
        GatheringShareGrant(
            GatheringGrantId("gg1"), guest, circle, gatheringId, now.minusSeconds(600), expiresAt, state,
            revokedAt = if (state == GatheringGrantState.Revoked) now.minusSeconds(60) else null
        )

    @Test
    fun `a grant expires by the clock, with nothing having to run`() {
        val expiring = grant(expiresAt = now.plusSeconds(60))

        assertTrue(GatheringGrantPolicy.isEffective(expiring, now))
        assertEquals(GatheringGrantState.Expired, GatheringGrantPolicy.evaluate(expiring, now.plusSeconds(61)))
    }

    @Test
    fun `revocation outranks an unexpired end date`() {
        val revoked = grant(state = GatheringGrantState.Revoked, expiresAt = now.plusSeconds(3_600))
        assertEquals(GatheringGrantState.Revoked, GatheringGrantPolicy.evaluate(revoked, now))
    }

    @Test
    fun `sharing defaults to ending with the occasion`() {
        val w = window(3_600)
        val expiry = GatheringGrantPolicy.defaultExpiry(w)

        assertTrue("sharing must not outlive the gathering by much", expiry.isAfter(w.endsAt))
        assertTrue(expiry.isBefore(w.endsAt!!.plusSeconds(3_600)))
    }

    // ---- tasks --------------------------------------------------------------------------------------

    private fun task(dueAt: Instant? = null, state: TaskState = TaskState.Open) = Task(
        id = TaskId("task_1"), circleId = circle, creator = host, title = "Take the bins out",
        dueAt = dueAt, state = state,
        completedBy = if (state == TaskState.Completed) guest else null,
        completedAt = if (state == TaskState.Completed) now.minusSeconds(60) else null,
        createdAt = now.minusSeconds(600), updatedAt = now.minusSeconds(600)
    )

    @Test
    fun `overdue is derived, and a task with no due date is never overdue`() {
        assertTrue(task(dueAt = now.minusSeconds(60)).isOverdueAt(now))
        assertFalse(task(dueAt = now.plusSeconds(60)).isOverdueAt(now))
        assertFalse("'sometime' is not a failure", task(dueAt = null).isOverdueAt(now))
        assertFalse(
            "a finished task is not overdue",
            task(dueAt = now.minusSeconds(60), state = TaskState.Completed).isOverdueAt(now)
        )
    }

    @Test
    fun `completing a task twice is the same completion, not a toggle`() {
        val open = task()
        val done = open.complete(guest, now)
        val again = done.complete(host, now.plusSeconds(30))

        assertEquals(TaskState.Completed, done.state)
        assertEquals(guest, done.completedBy)
        assertSame("the second tap must not re-attribute or undo the first", done, again)
    }

    @Test
    fun `reopening clears the completion so it cannot linger`() {
        val reopened = task(state = TaskState.Completed).reopen(now)

        assertEquals(TaskState.Open, reopened.state)
        assertNull(reopened.completedAt)
        assertNull(reopened.completedBy)
    }

    @Test
    fun `a completion records who and when together, or neither`() {
        val boom = runCatching { task().copy(state = TaskState.Completed, completedAt = now) }
        assertTrue("a completion without a person is incomplete", boom.isFailure)
    }

    @Test
    fun `an assignment says who is being asked`() {
        assertTrue(Assignment.Member(guest).concerns(guest))
        assertFalse(Assignment.Member(guest).concerns(host))
        assertTrue("everyone is asked", Assignment.WholeCircle.concerns(host))
        assertFalse("nobody is asked yet", Assignment.Unassigned.concerns(host))
    }

    // ---- shopping -----------------------------------------------------------------------------------

    private fun item() = ShoppingItem(
        id = ShoppingItemId("item_1"), listId = ShoppingListId("list_1"), name = "Milk",
        addedBy = host, createdAt = now.minusSeconds(600), updatedAt = now.minusSeconds(600)
    )

    @Test
    fun `ticking an item twice does not untick it`() {
        val ticked = item().complete(guest, now)
        val again = ticked.complete(host, now.plusSeconds(5))

        assertTrue(ticked.isCompleted)
        assertSame("two people in the same shop must not cancel each other out", ticked, again)
    }

    @Test
    fun `unticking is the one genuine reversal`() {
        val restored = item().complete(guest, now).uncomplete(now.plusSeconds(10))

        assertFalse(restored.isCompleted)
        assertNull(restored.completedBy)
    }

    // ---- birthdays ----------------------------------------------------------------------------------

    private fun birthday(day: MonthDay, year: Int? = null) = Birthday(
        id = BirthdayId("b1"), circleId = circle, subject = BirthdaySubject.Person("Grandmother"),
        day = day, year = year, addedBy = host, createdAt = now, updatedAt = now
    )

    @Test
    fun `the next birthday rolls into next year once this year's has passed`() {
        val b = birthday(MonthDay.of(3, 14))

        assertEquals(LocalDate.of(2027, 3, 14), b.nextOccurrence(LocalDate.of(2026, 9, 26)))
        assertEquals("today still counts as today", LocalDate.of(2026, 3, 14), b.nextOccurrence(LocalDate.of(2026, 3, 14)))
    }

    @Test
    fun `a leap-day birthday is observed on the 28th in common years`() {
        val b = birthday(MonthDay.of(2, 29))

        assertEquals(LocalDate.of(2027, 2, 28), b.nextOccurrence(LocalDate.of(2027, 1, 1)))
        assertEquals("and on the day itself in a leap year", LocalDate.of(2028, 2, 29), b.nextOccurrence(LocalDate.of(2028, 1, 1)))
    }

    @Test
    fun `an age is offered only when the year is known`() {
        assertNull(birthday(MonthDay.of(3, 14)).turningAgeOn(LocalDate.of(2026, 1, 1)))
        assertEquals(46, birthday(MonthDay.of(3, 14), year = 1980).turningAgeOn(LocalDate.of(2026, 1, 1)))
    }

    @Test
    fun `a person's name never reaches a log`() {
        assertFalse(birthday(MonthDay.of(3, 14)).toString().contains("Grandmother"))
    }

    // ---- announcements ------------------------------------------------------------------------------

    @Test
    fun `an announcement stops showing once it expires, and an open one stays`() {
        val temporary = Announcement(
            AnnouncementId("a1"), circle, host, "Dinner is at 7", postedAt = now, expiresAt = now.plusSeconds(3_600)
        )

        assertTrue(temporary.isVisibleAt(now.plusSeconds(60)))
        assertFalse(temporary.isVisibleAt(now.plusSeconds(3_601)))
        assertTrue(temporary.copy(expiresAt = null).isVisibleAt(now.plusSeconds(999_999)))
    }

    @Test
    fun `an announcement's words never reach a log`() {
        val a = Announcement(AnnouncementId("a1"), circle, host, "University is closed tomorrow", postedAt = now)
        assertFalse(a.toString().contains("University"))
    }

    // ---- event to place to navigation (docs/adr/0044) -----------------------------------------------

    private val hall = Venue(
        label = "Gulberg community hall",
        coordinate = Coordinate(31.5204, 74.3587),
        address = "12 Main Boulevard, Gulberg",
        source = VenueSource.SavedPlace
    )

    @Test
    fun `a gathering with a venue becomes a destination the trip flow understands`() {
        val destination = GatheringNavigation.destinationOf(gathering().copy(venue = hall), linkToGathering = true)!!

        assertEquals(hall.coordinate, destination.coordinate)
        assertEquals(DestinationSource.Event, destination.source)
        assertEquals("the trip knows which gathering it is to", gatheringId.value, destination.gatheringId)
    }

    @Test
    fun `the destination is named after the venue, never after the gathering`() {
        val surprise = gathering().copy(title = "Surprise party for Dad", venue = hall)

        val destination = GatheringNavigation.destinationOf(surprise, linkToGathering = true)!!

        // A destination label is shown to whoever the *trip* is shared with, who are not
        // necessarily the people who were invited. The title must not travel that far.
        assertEquals(hall.label, destination.label)
        assertFalse(destination.label.contains("Surprise"))
        assertFalse(destination.toString().contains("Surprise"))
    }

    @Test
    fun `without the sharing choice the journey carries no gathering at all`() {
        val destination = GatheringNavigation.destinationOf(gathering().copy(venue = hall), linkToGathering = false)!!

        assertNull("nothing links this trip to the gathering, so nobody there is told of it", destination.gatheringId)
        assertEquals("and the venue keeps its own provenance", DestinationSource.SavedPlace, destination.source)
    }

    @Test
    fun `there is nowhere to go when there is no venue, and nowhere to go once it is called off`() {
        assertNull("Cirava will not invent a coordinate", GatheringNavigation.destinationOf(gathering(), linkToGathering = true))
        assertNull(
            "a gathering that was called off is not a place to drive to",
            GatheringNavigation.destinationOf(gathering(cancelled = true).copy(venue = hall), linkToGathering = true)
        )
    }

    @Test
    fun `a venue longer than a destination allows is shortened, not refused`() {
        val long = hall.copy(label = "H".repeat(Venue.MAX_LABEL_LENGTH), address = "A".repeat(Venue.MAX_ADDRESS_LENGTH))

        val destination = GatheringNavigation.destinationOf(gathering().copy(venue = long), linkToGathering = true)!!

        assertEquals(NavigationDestination.MAX_LABEL_LENGTH, destination.label.length)
        assertEquals(NavigationDestination.MAX_ADDRESS_LENGTH, destination.address!!.length)
    }

    @Test
    fun `a venue with a blank address gives a destination with none`() {
        val destination = GatheringNavigation.destinationOf(
            gathering().copy(venue = hall.copy(address = "   ")), linkToGathering = true
        )!!

        assertNull(destination.address)
    }
}
