package com.cirava.app.data.planner

import android.content.Context
import androidx.core.content.edit
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleRepository
import com.cirava.app.domain.event.CiravaEvent
import com.cirava.app.domain.event.EventCategory
import com.cirava.app.domain.event.EventId
import com.cirava.app.domain.event.EventKind
import com.cirava.app.domain.event.EventPriority
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.identity.SessionState
import com.cirava.app.domain.notification.AppForegroundState
import com.cirava.app.domain.notification.NotificationService
import com.cirava.app.domain.notification.RemotePushDelivery
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringLifecycle
import com.cirava.app.domain.planner.GatheringView
import com.cirava.app.domain.planner.PlannerChange
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.TaskState
import com.cirava.app.domain.planner.PlannerGateway
import com.cirava.app.domain.planner.PlannerOutcome
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.UnavailablePlannerGateway
import com.cirava.contract.v1.PlannerChangeKinds
import com.cirava.contract.v1.PushKeys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns "something happened in the planner" into a notification for this person (docs/adr/0044).
 *
 * Before this existed `EventKind.GatheringInvited` and its siblings had templates, channels and a
 * tap target, and nothing ever produced one: a family member who planned dinner told nobody unless
 * their phones happened to have Cirava open. The server now wakes the phones a change concerns
 * ([PushKeys.PLANNER_TARGETS]); this reads what changed over the ordinary authorized routes and hands
 * one event to [NotificationService], whose policy (the person's switch, quiet hours, the budget,
 * foreground) decides what is shown.
 *
 * Two other ways in, because a push is not guaranteed to arrive (HyperOS drops data messages for an
 * app without Autostart): every return to the foreground, and every realtime planner frame while the
 * app is open, look for invitations and announcements this phone has not announced yet. [announced]
 * is what keeps the three paths from saying the same thing twice.
 */
class PlannerNotifier(
    private val me: () -> AccountId?,
    private val gateway: PlannerGateway,
    private val announced: AnnouncedPlannerItems,
    private val clock: Clock,
    private val emit: suspend (CiravaEvent) -> Unit
) {
    private val one = Mutex()

    /** One wake-up from the server. Anything that cannot be read now is left for the next catch-up. */
    suspend fun onWakeUp(targetType: String, targetId: String) = one.withLock {
        val me = me() ?: return@withLock
        when (targetType) {
            PushKeys.TARGET_ANNOUNCEMENT -> announcementsIn(CircleId(targetId), me)
            PushKeys.TARGET_TASK_ASSIGNED -> tasksIn(CircleId(targetId), me)
            PushKeys.TARGET_GATHERING_INVITED, PushKeys.TARGET_GATHERING_CHANGED,
            PushKeys.TARGET_GATHERING_CANCELLED, PushKeys.TARGET_GATHERING_SOON -> {
                val id = runCatching { GatheringId(targetId) }.getOrNull() ?: return@withLock
                // The server decides whether this person may see it; a gathering they may not see is
                // NotFound, and nothing is shown — not even that something exists.
                val view = (gateway.gathering(id) as? PlannerOutcome.Ok)?.value ?: return@withLock
                gatheringEvent(targetType, view, me)
            }
        }
    }

    /**
     * Invitations and announcements the phone has not yet announced, in every circle it is in.
     * Bounded on purpose: the next month of gatherings, created in the last week, so opening the app
     * after a long time away is one line per real invitation rather than a flood of old ones.
     */
    suspend fun catchUp(circles: List<CircleId>) = one.withLock {
        val me = me() ?: return@withLock
        circles.forEach { circle ->
            invitationsIn(circle, me)
            announcementsIn(circle, me)
            tasksIn(circle, me)
        }
    }

    /** A realtime frame while the app is open: the same catch-up, for the one circle it named. */
    suspend fun onRealtime(change: PlannerChange) = one.withLock {
        val me = me() ?: return@withLock
        when (change.kind) {
            PlannerChangeKinds.GATHERING -> invitationsIn(change.circleId, me)
            PlannerChangeKinds.ANNOUNCEMENT -> announcementsIn(change.circleId, me)
            PlannerChangeKinds.TASK -> tasksIn(change.circleId, me)
        }
    }

    private suspend fun gatheringEvent(targetType: String, view: GatheringView, me: AccountId) {
        val g = view.gathering
        val kind: EventKind
        val key: String
        when (targetType) {
            PushKeys.TARGET_GATHERING_INVITED -> {
                // Your own plan is not news to you, and a gathering already called off is not an invitation.
                if (g.host == me || g.lifecycle == GatheringLifecycle.Cancelled) return
                kind = EventKind.GatheringInvited(g.id); key = invitedKey(g.id)
            }
            PushKeys.TARGET_GATHERING_CHANGED -> {
                if (g.lifecycle == GatheringLifecycle.Cancelled) return
                // Each edit is its own news; the same edit heard twice is not.
                kind = EventKind.GatheringChanged(g.id); key = "changed:${g.id.value}:${g.updatedAt.toEpochMilli()}"
            }
            PushKeys.TARGET_GATHERING_CANCELLED -> {
                if (g.lifecycle != GatheringLifecycle.Cancelled) return
                kind = EventKind.GatheringCancelled(g.id); key = "cancelled:${g.id.value}"
            }
            PushKeys.TARGET_GATHERING_SOON -> {
                if (g.lifecycle == GatheringLifecycle.Cancelled) return
                kind = EventKind.GatheringStartingSoon(g.id); key = "soon:${g.id.value}:${g.window.startsAt.epochSecond}"
            }
            else -> return
        }
        announce(key, event(me, actor = g.host, circle = g.circleId, kind = kind))
    }

    private suspend fun invitationsIn(circle: CircleId, me: AccountId) {
        val now = clock.instant()
        val views = (gateway.calendar(circle, now.minus(Duration.ofHours(1)), now.plus(CATCH_UP_AHEAD)) as? PlannerOutcome.Ok)?.value ?: return
        val recent = now.minus(CATCH_UP_CREATED_WITHIN)
        views.filter { v ->
            val g = v.gathering
            // Asked and not yet answered: the one state in which somebody is waiting on this person.
            v.myRsvp == Rsvp.Pending && g.host != me && g.lifecycle == GatheringLifecycle.Scheduled && !g.createdAt.isBefore(recent)
        }.forEach { v ->
            announce(invitedKey(v.gathering.id), event(me, actor = v.gathering.host, circle = circle, kind = EventKind.GatheringInvited(v.gathering.id)))
        }
    }

    private suspend fun announcementsIn(circle: CircleId, me: AccountId) {
        val now = clock.instant()
        val list = (gateway.announcements(circle) as? PlannerOutcome.Ok)?.value ?: return
        val fresh = list.filter {
            it.author != me && it.isVisibleAt(now) && !it.postedAt.isBefore(now.minus(CATCH_UP_CREATED_WITHIN)) &&
                !announced.contains(announcementKey(it.id.value))
        }
        if (fresh.isEmpty()) return
        // Several new notices in one circle are one line: the words are read in the app, not the tray.
        val actor = fresh.map { it.author }.distinct().singleOrNull()
        emit(event(me, actor = actor, circle = circle, kind = EventKind.AnnouncementPosted))
        fresh.forEach { announced.add(announcementKey(it.id.value)) }
    }

    /**
     * Tasks somebody else gave this person and they have not been told about. The server does not say
     * who assigned one, so one this person made themselves is assumed to be their own doing.
     */
    private suspend fun tasksIn(circle: CircleId, me: AccountId) {
        val recent = clock.instant().minus(CATCH_UP_CREATED_WITHIN)
        val list = (gateway.tasks(circle) as? PlannerOutcome.Ok)?.value ?: return
        list.filter { (it.assignment as? Assignment.Member)?.accountId == me && it.creator != me && it.state == TaskState.Open && !it.updatedAt.isBefore(recent) }
            .forEach { announce(taskKey(it.id.value), event(me, actor = it.creator, circle = circle, kind = EventKind.TaskAssigned(it.id))) }
    }

    private suspend fun announce(key: String, event: CiravaEvent) {
        if (announced.contains(key)) return
        emit(event)
        announced.add(key)
    }

    private fun event(me: AccountId, actor: AccountId?, circle: CircleId, kind: EventKind) = CiravaEvent(
        id = EventId(UUID.randomUUID().toString()),
        occurredAt = clock.instant(),
        category = EventCategory.Planner,
        // An invitation and a reminder are worth a sound; an edit or a notice is ordinary news.
        priority = EventPriority.Normal,
        recipient = me,
        // A reminder reaches the host too, and an event is never addressed to its own actor.
        actor = actor?.takeIf { it != me },
        circleId = circle,
        kind = kind
    )

    companion object {
        val CATCH_UP_AHEAD: Duration = Duration.ofDays(31)
        val CATCH_UP_CREATED_WITHIN: Duration = Duration.ofDays(7)

        fun invitedKey(id: GatheringId) = "invited:${id.value}"
        fun announcementKey(id: String) = "announcement:$id"
        fun taskKey(id: String) = "task:$id"
    }
}

/** Starts [PlannerNotifier] on the app's three ways in: push, foreground, realtime. */
@Singleton
class PlannerNotificationSync @Inject constructor(
    private val identity: IdentityRepository,
    private val gateway: PlannerGateway,
    private val circles: CircleRepository,
    private val push: RemotePushDelivery,
    private val foreground: AppForegroundState,
    private val cloud: com.cirava.app.data.location.cloud.LocationCloudService,
    notifications: NotificationService,
    private val announced: AnnouncedPlannerItems,
    private val clock: Clock,
    private val scope: CoroutineScope
) {
    private val notifier = PlannerNotifier(
        me = { (identity.sessionState.value as? SessionState.Authenticated)?.session?.accountId },
        gateway = gateway,
        announced = announced,
        clock = clock,
        emit = { notifications.evaluate(it) }
    )
    private var started = false

    fun start() {
        if (started || gateway === UnavailablePlannerGateway) return
        started = true
        push.onWakeUp { w -> if (w.targetType in PushKeys.PLANNER_TARGETS) notifier.onWakeUp(w.targetType, w.targetId) }
        scope.launch { cloud.plannerChanges.collect { notifier.onRealtime(it) } }
        scope.launch {
            identity.awaitSessionState()
            combine(identity.sessionState, foreground.isForeground) { s, f -> s to f }.distinctUntilChanged().collectLatest { (state, inForeground) ->
                if (state is SessionState.Authenticated && inForeground) {
                    val mine = circles.observeCirclesFor(state.session.accountId).first()
                        .filter { CircleLifecyclePolicy.isActive(it, clock.instant()) }
                        .map { it.id }
                    notifier.catchUp(mine)
                }
                // Whoever signs in next on this phone starts with nothing from the person before.
                if (state is SessionState.Unauthenticated || state is SessionState.Revoked) announced.clear()
            }
        }
    }
}

/** Which planner items this phone has already announced: identifiers only, nothing about anybody. */
interface AnnouncedPlannerItems {
    fun contains(key: String): Boolean
    fun add(key: String)
    fun clear()
}

class SharedPreferencesAnnouncedPlannerItems @Inject constructor(
    @ApplicationContext context: Context
) : AnnouncedPlannerItems {
    private val prefs = context.getSharedPreferences("cirava.planner_announced", Context.MODE_PRIVATE)

    override fun contains(key: String): Boolean = key in keys()

    override fun add(key: String) {
        val next = (keys() + key).toList().takeLast(MAX)
        prefs.edit { putString(KEY, next.joinToString(",")) }
    }

    override fun clear() = prefs.edit { clear() }

    private fun keys(): LinkedHashSet<String> =
        prefs.getString(KEY, null)?.split(',')?.filter { it.isNotBlank() }?.toCollection(LinkedHashSet()) ?: LinkedHashSet()

    private companion object {
        const val KEY = "announced"
        const val MAX = 500
    }
}
