package com.cirava.app.data.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.notification.NotificationTemplates
import com.cirava.app.domain.notification.NotificationTarget
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringLifecycle
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.PlannerChange
import com.cirava.app.domain.planner.PlannerError
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.PlannerOutcome
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.UnavailablePlannerGateway
import com.cirava.contract.v1.PlannerChangeKinds
import com.cirava.contract.v1.PushKeys
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A gathering somebody planned reaches everyone it concerns as a notification (the defect: nothing
 * ever produced `GatheringInvited`), through whichever of push, foreground or realtime gets there
 * first — and exactly once.
 */
class PlannerNotifierTest {

    private val now = Instant.parse("2026-11-23T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val me = AccountId("acct_me")
    private val host = AccountId("acct_host")
    private val family = CircleId("circle_family")

    private class Memory : AnnouncedPlannerItems {
        override fun clear() = Unit
        val keys = mutableSetOf<String>()
        override fun contains(key: String) = key in keys
        override fun add(key: String) { keys += key }
    }

    private class Gateway : PlannerGateway by UnavailablePlannerGateway {
        val gatherings = mutableMapOf<String, GatheringView>()
        var announcementList: List<Announcement> = emptyList()
        var offline = false
        var taskList: List<com.cirava.app.domain.planner.Task> = emptyList()
        override suspend fun tasks(circleId: CircleId): PlannerOutcome<List<com.cirava.app.domain.planner.Task>> =
            if (offline) PlannerOutcome.Err(PlannerError.NoNetwork) else PlannerOutcome.Ok(taskList)
        override suspend fun gathering(gatheringId: GatheringId): PlannerOutcome<GatheringView> =
            if (offline) PlannerOutcome.Err(PlannerError.NoNetwork)
            else gatherings[gatheringId.value]?.let { PlannerOutcome.Ok(it) } ?: PlannerOutcome.Err(PlannerError.NotFound)
        override suspend fun calendar(circleId: CircleId, from: Instant, to: Instant): PlannerOutcome<List<GatheringView>> =
            if (offline) PlannerOutcome.Err(PlannerError.NoNetwork)
            else PlannerOutcome.Ok(gatherings.values.filter { it.gathering.circleId == circleId && !it.gathering.window.startsAt.isBefore(from) && it.gathering.window.startsAt.isBefore(to) })
        override suspend fun announcements(circleId: CircleId): PlannerOutcome<List<Announcement>> =
            if (offline) PlannerOutcome.Err(PlannerError.NoNetwork) else PlannerOutcome.Ok(announcementList.filter { it.circleId == circleId })
    }

    private val gateway = Gateway()
    private val memory = Memory()
    private val emitted = mutableListOf<CiravaEvent>()
    private var signedIn: AccountId? = me
    private val notifier = PlannerNotifier({ signedIn }, gateway, memory, clock) { emitted += it }

    private fun gathering(
        id: String,
        by: AccountId = host,
        myRsvp: Rsvp? = Rsvp.Pending,
        startsIn: Duration = Duration.ofDays(2),
        createdAgo: Duration = Duration.ofMinutes(1),
        cancelled: Boolean = false,
        updatedAt: Instant = now.minus(createdAgo)
    ): GatheringView {
        val created = now.minus(createdAgo)
        val g = Gathering(
            id = GatheringId(id), circleId = family, host = by, title = "Dinner",
            window = TimeWindow(now.plus(startsIn), now.plus(startsIn).plusSeconds(7_200), ZoneId.of("Asia/Karachi")),
            lifecycle = if (cancelled) GatheringLifecycle.Cancelled else GatheringLifecycle.Scheduled,
            createdAt = created, updatedAt = updatedAt, cancelledAt = if (cancelled) updatedAt else null
        )
        return GatheringView(g, myRsvp, RsvpSummary(0, 0, 0, 1)).also { gateway.gatherings[id] = it }
    }

    @Test
    fun `a new gathering pushed to this phone becomes one GatheringInvited notification that opens it`() = runTest {
        gathering("g1")
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "g1")

        val event = emitted.single()
        assertEquals(EventCategory.Planner, event.category)
        assertEquals(EventKind.GatheringInvited(GatheringId("g1")), event.kind)
        assertEquals(me, event.recipient)
        assertEquals(host, event.actor)
        assertEquals(family, event.circleId)
        // The tap re-authorizes on that gathering rather than dropping the person on a list.
        assertEquals(NotificationTarget.OpenGathering(GatheringId("g1")), NotificationTemplates.targetFor(event))
    }

    @Test
    fun `push, foreground and realtime tell the same invitation once`() = runTest {
        gathering("g1")
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "g1")
        notifier.catchUp(listOf(family))
        notifier.onRealtime(PlannerChange(family, PlannerChangeKinds.GATHERING, "g1"))
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "g1")
        assertEquals(1, emitted.size)
    }

    @Test
    fun `a task somebody gives me is one notification, however it is heard about`() = runTest {
        fun task(id: String, creator: AccountId, to: AccountId?) = com.cirava.app.domain.planner.Task(
            id = com.cirava.app.domain.planner.TaskId(id), circleId = family, creator = creator, title = "Collect the cake",
            assignment = to?.let { com.cirava.app.domain.planner.Assignment.Member(it) } ?: com.cirava.app.domain.planner.Assignment.Unassigned,
            createdAt = now.minusSeconds(60), updatedAt = now.minusSeconds(60)
        )
        gateway.taskList = listOf(task("t1", host, me), task("t2", me, me), task("t3", host, null), task("t4", host, host))
        notifier.onWakeUp(PushKeys.TARGET_TASK_ASSIGNED, family.value)
        notifier.catchUp(listOf(family))
        notifier.onRealtime(PlannerChange(family, PlannerChangeKinds.TASK, "t1"))
        assertEquals(listOf(EventKind.TaskAssigned(com.cirava.app.domain.planner.TaskId("t1"))), emitted.map { it.kind })
        assertEquals(host, emitted.single().actor)
    }

    @Test
    fun `a missed push is caught up on the next foreground`() = runTest {
        gathering("g1")
        gathering("g2", myRsvp = Rsvp.Going) // already answered: nobody is waiting on them
        gathering("g3", myRsvp = null) // visible, not invited: the push told them; catch-up does not guess
        gathering("g4", by = me) // their own plan
        gathering("g5", createdAgo = Duration.ofDays(30)) // old news
        gathering("g6", cancelled = true)
        notifier.catchUp(listOf(family))
        assertEquals(listOf(EventKind.GatheringInvited(GatheringId("g1"))), emitted.map { it.kind })
    }

    @Test
    fun `the host is never told about their own gathering and nothing is shown for one they may not see`() = runTest {
        gathering("mine", by = me)
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "mine")
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "not-visible")
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun `offline leaves nothing announced, so the next way in still tells them`() = runTest {
        gathering("g1")
        gateway.offline = true
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "g1")
        assertTrue(emitted.isEmpty())
        gateway.offline = false
        notifier.catchUp(listOf(family))
        assertEquals(1, emitted.size)
    }

    @Test
    fun `each edit is news once, a cancellation is news once, and a reminder reaches the host without naming them as actor`() = runTest {
        gathering("g1", updatedAt = now.minusSeconds(30))
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_CHANGED, "g1")
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_CHANGED, "g1")
        gathering("g1", updatedAt = now.minusSeconds(10))
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_CHANGED, "g1")
        assertEquals(2, emitted.count { it.kind is EventKind.GatheringChanged })

        gathering("g1", cancelled = true, updatedAt = now.minusSeconds(5))
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_CANCELLED, "g1")
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_CANCELLED, "g1")
        assertEquals(1, emitted.count { it.kind is EventKind.GatheringCancelled })

        gathering("hosted", by = me, startsIn = Duration.ofMinutes(45))
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_SOON, "hosted")
        val soon = emitted.last()
        assertEquals(EventKind.GatheringStartingSoon(GatheringId("hosted")), soon.kind)
        assertNull("an event is never addressed to its own actor", soon.actor)
    }

    @Test
    fun `new announcements by others are one notification per circle, and only once`() = runTest {
        fun note(id: String, by: AccountId, ago: Duration = Duration.ofMinutes(5)) =
            Announcement(AnnouncementId(id), family, by, "Bins tonight", now.minus(ago))
        gateway.announcementList = listOf(note("a1", host), note("a2", host), note("mine", me), note("old", host, Duration.ofDays(20)))
        notifier.onWakeUp(PushKeys.TARGET_ANNOUNCEMENT, family.value)
        notifier.onRealtime(PlannerChange(family, PlannerChangeKinds.ANNOUNCEMENT, "a2"))
        notifier.catchUp(listOf(family))

        val event = emitted.single()
        assertEquals(EventKind.AnnouncementPosted, event.kind)
        assertEquals(host, event.actor)
        // The tap opens that circle's notices, not Today's summary of everything.
        assertEquals(NotificationTarget.OpenAnnouncements(family), NotificationTemplates.targetFor(event))
    }

    @Test
    fun `signed out hears nothing`() = runTest {
        gathering("g1")
        signedIn = null
        notifier.onWakeUp(PushKeys.TARGET_GATHERING_INVITED, "g1")
        notifier.catchUp(listOf(family))
        assertTrue(emitted.isEmpty())
    }
}
