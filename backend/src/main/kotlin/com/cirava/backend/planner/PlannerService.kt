package com.cirava.backend.planner

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.AuthorizationContext
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.ArrivalState
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.Attendee
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringGrantId
import com.cirava.app.domain.planner.GatheringGrantPolicy
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringLifecycle
import com.cirava.app.domain.planner.GatheringShareGrant
import com.cirava.app.domain.planner.RecurrenceSchedule
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.RsvpSummary
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TaskState
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.trips.TripStore
import com.cirava.contract.v1.PlannerLimits
import com.cirava.contract.v1.PlannerReasons
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Why a planner call was refused, in the service's own vocabulary; the route maps these to the wire. */
sealed interface PlannerFailure {
    data class Invalid(val reason: String, val message: String) : PlannerFailure
    data class NotFound(val reason: String) : PlannerFailure
    data class Denied(val reason: String) : PlannerFailure
    /** Somebody else changed the row since this editor read it. */
    data object Stale : PlannerFailure
}

sealed interface PlannerOutcome<out T> {
    data class Ok<T>(val value: T) : PlannerOutcome<T>
    data class Err(val failure: PlannerFailure) : PlannerOutcome<Nothing>
}

/** A write's result, plus who should hear about it now. */
data class PlannerFanOut<T>(val value: T, val circleId: UUID, val recipients: Set<UUID>)

/** One gathering as a reader is allowed to see it. */
data class GatheringView(
    val gathering: Gathering,
    val myRsvp: Rsvp?,
    val summary: RsvpSummary,
    val occurrences: List<Instant> = emptyList(),
    /**
     * Whether *this reader* currently lets the circle see them on the way to it — their own
     * grant, evaluated against the clock rather than read off the row (docs/adr/0044).
     *
     * It is here because a switch that always opens in the "off" position while the grant is
     * live is a lie the app tells about the person's own choice, and because a trip is only
     * linked to a gathering where that choice was actually made.
     */
    val sharingArrival: Boolean = false
)

/**
 * The planner on the server (docs/adr/0044).
 *
 * Every decision that could be "may they?" goes through `PermissionEvaluator` over rows, the
 * same evaluator the app runs. There is no second rule set here and no `if (role == …)`
 * anywhere in this file: where a rule looks like a role check it is because the evaluator
 * returned `Basis.OwnerRole`, not because this service decided.
 */
class PlannerService(
    private val db: Db,
    private val clock: Clock,
    private val cancelledRetention: Duration = Duration.ofDays(PlannerLimits.CANCELLED_RETENTION_DAYS),
    /**
     * Where a gathering's changes become automation facts (docs/adr/0046). Defaulted to the no-op, so
     * a deployment or a test without automation behaves exactly as it did before.
     */
    private val facts: com.cirava.backend.automation.AutomationFacts = com.cirava.backend.automation.AutomationFacts.None,
    /**
     * Where a planner change becomes a push to the people it concerns (see [PlannerPushEvents]).
     * Null leaves a test or a deployment without push exactly as it was; the realtime frame the
     * routes publish is unaffected either way.
     */
    private val outbox: com.cirava.backend.events.OutboxWriter? = null
) {

    // ---- reads ------------------------------------------------------------------------------------

    /**
     * The circle's calendar for a window.
     *
     * The window is required and bounded: a planner that will happily return three years of
     * history is the query that gets slow first, and the one that costs the most to serve.
     */
    suspend fun calendar(actor: UUID, circleId: UUID, from: Instant, to: Instant): PlannerOutcome<List<GatheringView>> = db.read { tx ->
        if (to.isBefore(from)) return@read invalid("Malformed", "A calendar window ends after it begins.")
        if (Duration.between(from, to).toDays() > PlannerLimits.MAX_CALENDAR_DAYS) {
            return@read invalid("Malformed", "A calendar window is at most ${PlannerLimits.MAX_CALENDAR_DAYS} days.")
        }
        val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@read PlannerOutcome.Err(gate)

        val rows = PlannerStore.gatheringsInWindow(tx, circleId, from, to)
        val ids = rows.map { UUID.fromString(it.id.value) }
        val attendees = PlannerStore.attendeesOf(tx, ids)
        val exceptions = PlannerStore.exceptionsOf(tx, ids)
        val shares = PlannerStore.sharesOf(tx, ids, actor)
        val me = AccountId(actor.toString())
        val now = clock.instant()

        val views = rows.mapNotNull { g ->
            val gid = UUID.fromString(g.id.value)
            val mine = attendees[gid]?.firstOrNull { it.accountId == me }
            // The same visibility rule the evaluator applies, asked of it rather than repeated.
            if (!canSee(tx, actor, g, mine)) return@mapNotNull null
            GatheringView(
                gathering = g,
                myRsvp = mine?.rsvp,
                summary = RsvpSummary.of(attendees[gid].orEmpty()),
                occurrences = RecurrenceSchedule.expand(g.window, g.recurrence, exceptions[gid].orEmpty(), from, to),
                sharingArrival = shares[gid]?.let { GatheringGrantPolicy.isEffective(it, now) } == true
            )
        }
        PlannerOutcome.Ok(views)
    }

    suspend fun gathering(actor: UUID, gatheringId: UUID): PlannerOutcome<GatheringView> = db.read { tx ->
        val g = PlannerStore.getGathering(tx, gatheringId)
            ?: return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val me = AccountId(actor.toString())
        val mine = PlannerStore.attendee(tx, gatheringId, actor)
        if (!canSee(tx, actor, g, mine)) {
            // A gathering somebody may not see is reported as absent, not as forbidden: "you are not
            // allowed to see this" still tells them it exists, which is what InvitedOnly exists to avoid.
            return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        }
        val all = PlannerStore.attendees(tx, gatheringId)
        val share = PlannerStore.findShare(tx, gatheringId, actor)
        PlannerOutcome.Ok(
            GatheringView(
                gathering = g,
                myRsvp = mine?.rsvp ?: all.firstOrNull { it.accountId == me }?.rsvp,
                summary = RsvpSummary.of(all),
                sharingArrival = share?.let { GatheringGrantPolicy.isEffective(it, clock.instant()) } == true
            )
        )
    }

    /**
     * Who is coming, and — only where the evaluator allows it — whether they are on their way.
     *
     * Arrival is asked of `ViewGatheringArrival` per attendee. Sharing a gathering is a separate
     * decision from attending it, so an attendee without a grant reads as `NotSharing`, which is
     * a complete answer rather than a gap.
     *
     * The progress itself comes from the trip the traveller said was to this gathering
     * (docs/adr/0044): the ordinary Phase 14 trip, with its ordinary states and its own ETA.
     * Nothing here plans, matches or infers a journey — a trip that merely ends near the venue
     * is not a trip to it, and Cirava will not say it is.
     */
    suspend fun attendees(actor: UUID, gatheringId: UUID): PlannerOutcome<List<com.cirava.app.domain.planner.AttendeeArrival>> = db.read { tx ->
        val g = PlannerStore.getGathering(tx, gatheringId)
            ?: return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val mine = PlannerStore.attendee(tx, gatheringId, actor)
        if (!canSee(tx, actor, g, mine)) {
            return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        }
        val now = clock.instant()
        val circleId = UUID.fromString(g.circleId.value)
        val all = PlannerStore.attendees(tx, gatheringId)

        // Everything the decisions below need, read once rather than once per attendee. Asking the
        // evaluator about ten people used to cost fifty queries, and four of every five fetched
        // something `ViewGatheringArrival` never consults — including each attendee's *location*
        // grant, which is a different consent about a different question and has no business being
        // read to answer this one.
        //
        // The evaluator is still asked per attendee, on that attendee's own rows, and still checks
        // the gathering id on the grant it is handed. This batches the lookups; it decides nothing.
        val circle = CircleStore.getCircle(tx, circleId)
            ?: return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.NOT_A_MEMBER))
        val memberships = CircleStore.memberships(tx, circleId).associateBy { it.accountId.value }
        val grants = PlannerStore.sharesIn(tx, gatheringId)

        // Authorization first, then the query: the trips of people whose progress this reader may
        // not see are never read at all, rather than read and then filtered out by a caller who
        // might one day forget to.
        val visible = all.map { UUID.fromString(it.accountId.value) }.filterTo(HashSet()) { who ->
            // Your own progress is always yours. Reading "not sharing" on your own line while
            // sharing is the kind of small lie that teaches people the whole screen is guesswork.
            who == actor || allowsArrival(
                viewer = actor,
                attendee = who,
                circleId = circleId,
                gathering = g,
                // Exactly the facts the rule reads, and nothing else. `gathering` and `attendee`
                // are left absent because `ViewGatheringArrival` does not consult them: handing
                // an evaluator facts it has no use for is how a rule quietly starts using one.
                context = AuthorizationContext(
                    circle = circle,
                    subjectMembership = memberships[actor.toString()],
                    targetMembership = memberships[who.toString()],
                    now = now,
                    gatheringGrant = grants[who]
                )
            )
        }
        val trips = TripStore.tripsToGathering(tx, gatheringId, visible)

        val lines = all.map { a ->
            val who = UUID.fromString(a.accountId.value)
            val trip = trips[who]
            val eta = trip?.etaSnapshot()
            com.cirava.app.domain.planner.ArrivalVisibility.resolve(
                accountId = a.accountId,
                rsvp = a.rsvp,
                authorized = who in visible,
                tripState = trip?.state,
                eta = eta,
                // An ETA worked out a long time ago looks exactly like one worked out now. Past
                // the shared freshness bound it is a gap in knowledge, and reads as one.
                etaFreshEnough = eta != null && eta.isPresentable(now)
            )
        }
        PlannerOutcome.Ok(lines)
    }

    // ---- gathering writes -------------------------------------------------------------------------

    /** Creates a gathering and invites the chosen members. Idempotent on the device's own id. */
    suspend fun createGathering(
        actor: UUID,
        circleId: UUID,
        draft: Gathering,
        invite: List<UUID>
    ): PlannerOutcome<PlannerFanOut<GatheringView>> = db.transaction { tx ->
        val now = clock.instant()
        if (invite.size > PlannerLimits.MAX_INVITES_PER_CALL) {
            return@transaction invalid("Malformed", "At most ${PlannerLimits.MAX_INVITES_PER_CALL} people per call.")
        }
        val gate = authorize(tx, actor, Action.CreateGathering, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val id = UUID.fromString(draft.id.value)
        val existing = PlannerStore.getGathering(tx, id, forUpdate = true)
        if (existing != null) {
            // A retry, not a second gathering. Someone else's id is a conflict, not a takeover.
            if (existing.host.value != actor.toString()) {
                return@transaction PlannerOutcome.Err(PlannerFailure.Denied(PlannerReasons.NOT_THE_HOST))
            }
            return@transaction PlannerOutcome.Ok(fanOut(tx, existing, circleId, actor))
        }
        PlannerStore.insertGathering(tx, draft)
        for (account in invite.distinct()) {
            val membership = CircleStore.getMembership(tx, circleId, account)
            if (membership == null || membership.state != MembershipState.Active) {
                return@transaction PlannerOutcome.Err(PlannerFailure.Denied(PlannerReasons.NOT_A_MEMBER))
            }
            if (account == actor) continue // hosting is not an RSVP
            PlannerStore.invite(tx, Attendee(draft.id, AccountId(account.toString()), invitedAt = now))
        }
        val created = fanOut(tx, PlannerStore.getGathering(tx, id)!!, circleId, actor)
        // Everybody the new gathering is visible to, except its host, hears about it — on the same
        // transaction, so a gathering that rolled back is never announced. Only here and not on the
        // retry above: a replayed create is the same gathering and must not ring everyone again.
        notify(tx, PlannerPushEvents.GATHERING_CREATED, circleId, draft.id.value, created.recipients - actor)
        PlannerOutcome.Ok(created)
    }

    /**
     * Edits a gathering. The write carries the version the editor last saw; if the row has moved
     * on, the write is refused rather than overwriting whatever the other person did.
     */
    suspend fun updateGathering(
        actor: UUID,
        gatheringId: UUID,
        ifUnchangedSince: Instant?,
        edit: (Gathering) -> Gathering
    ): PlannerOutcome<PlannerFanOut<GatheringView>> = db.transaction { tx ->
        val now = clock.instant()
        val g = PlannerStore.getGathering(tx, gatheringId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val circleId = UUID.fromString(g.circleId.value)
        val gate = authorize(tx, actor, Action.EditGathering, gatheringResource(g), gathering = g)
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val updated = runCatching { edit(g).copy(updatedAt = now) }.getOrElse {
            return@transaction invalid("Malformed", it.message ?: "That change is not valid.")
        }
        if (!PlannerStore.updateGathering(tx, updated, ifUnchangedSince)) {
            return@transaction PlannerOutcome.Err(PlannerFailure.Stale)
        }
        val changed = fanOut(tx, PlannerStore.getGathering(tx, gatheringId)!!, circleId, actor)
        notify(tx, PlannerPushEvents.GATHERING_CHANGED, circleId, g.id.value, changed.recipients + UUID.fromString(g.host.value) - actor)
        PlannerOutcome.Ok(changed)
    }

    /** Calls a gathering off. The host may, and so may the circle's owner or admin — the evaluator decides. */
    suspend fun cancelGathering(actor: UUID, gatheringId: UUID): PlannerOutcome<PlannerFanOut<GatheringView>> =
        cancelInTransaction(actor, gatheringId).also { announce(it, FactKind.GatheringCancelled) }

    private suspend fun cancelInTransaction(actor: UUID, gatheringId: UUID): PlannerOutcome<PlannerFanOut<GatheringView>> = db.transaction { tx ->
        val now = clock.instant()
        val g = PlannerStore.getGathering(tx, gatheringId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val circleId = UUID.fromString(g.circleId.value)
        val gate = authorize(tx, actor, Action.CancelGathering, gatheringResource(g), gathering = g)
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val alreadyCancelled = g.lifecycle == GatheringLifecycle.Cancelled
        val cancelled = g.copy(lifecycle = GatheringLifecycle.Cancelled, cancelledAt = now, updatedAt = now)
        PlannerStore.updateGathering(tx, cancelled, expectedUpdatedAt = null)
        // Sharing ends with the occasion: nobody keeps being visible on their way to something
        // that is not happening.
        PlannerStore.attendees(tx, gatheringId).forEach {
            PlannerStore.revokeShare(tx, gatheringId, UUID.fromString(it.accountId.value), now)
        }
        val result = fanOut(tx, PlannerStore.getGathering(tx, gatheringId)!!, circleId, actor)
        // Called off once: a second cancel (a retry, or two people tapping it) tells nobody again.
        // The host too, when it was an owner or admin who called it off.
        if (!alreadyCancelled) notify(tx, PlannerPushEvents.GATHERING_CANCELLED, circleId, g.id.value, result.recipients + UUID.fromString(g.host.value) - actor)
        PlannerOutcome.Ok(result)
    }

    /**
     * An invitee's answer, and their separate choice about being seen on the way.
     *
     * The two are stored independently on purpose: declining while still sharing, or coming
     * without sharing, are both things people legitimately want.
     */
    suspend fun respond(
        actor: UUID,
        gatheringId: UUID,
        answer: Rsvp,
        shareArrival: Boolean
    ): PlannerOutcome<PlannerFanOut<GatheringView>> = db.transaction { tx ->
        val now = clock.instant()
        if (answer == Rsvp.Pending) return@transaction invalid("Malformed", "Answering is not the same as being asked again.")
        val g = PlannerStore.getGathering(tx, gatheringId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val circleId = UUID.fromString(g.circleId.value)
        val mine = PlannerStore.attendee(tx, gatheringId, actor)
        val gate = authorize(tx, actor, Action.RespondToGathering, gatheringResource(g), gathering = g, attendee = mine)
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        PlannerStore.respond(tx, mine!!.respond(answer, now))
        if (shareArrival) {
            if (PlannerStore.findShare(tx, gatheringId, actor)?.state != com.cirava.app.domain.planner.GatheringGrantState.Granted) {
                PlannerStore.insertShare(
                    tx,
                    GatheringShareGrant(
                        id = GatheringGrantId(UUID.randomUUID().toString()),
                        granter = AccountId(actor.toString()),
                        circleId = g.circleId,
                        gatheringId = g.id,
                        createdAt = now,
                        // Sharing ends with the occasion, not with the person forgetting about it.
                        expiresAt = GatheringGrantPolicy.defaultExpiry(g.window)
                    )
                )
            }
        } else {
            PlannerStore.revokeShare(tx, gatheringId, actor, now)
        }
        PlannerOutcome.Ok(fanOut(tx, g, circleId, actor))
    }

    suspend fun invite(actor: UUID, gatheringId: UUID, accounts: List<UUID>): PlannerOutcome<PlannerFanOut<GatheringView>> = db.transaction { tx ->
        val now = clock.instant()
        val g = PlannerStore.getGathering(tx, gatheringId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND))
        val circleId = UUID.fromString(g.circleId.value)
        val gate = authorize(tx, actor, Action.ManageAttendees, gatheringResource(g), gathering = g)
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val newlyInvited = HashSet<UUID>()
        for (account in accounts.distinct().take(PlannerLimits.MAX_INVITES_PER_CALL)) {
            val membership = CircleStore.getMembership(tx, circleId, account)
            if (membership == null || membership.state != MembershipState.Active) {
                return@transaction PlannerOutcome.Err(PlannerFailure.Denied(PlannerReasons.NOT_A_MEMBER))
            }
            if (account == actor) continue
            if (PlannerStore.invite(tx, Attendee(g.id, AccountId(account.toString()), invitedAt = now)) > 0) newlyInvited += account
        }
        // Only the people this call actually invited: somebody invited twice is not told twice.
        notify(tx, PlannerPushEvents.GATHERING_INVITED, circleId, g.id.value, newlyInvited)
        PlannerOutcome.Ok(fanOut(tx, g, circleId, actor))
    }

    // ---- tasks ------------------------------------------------------------------------------------

    suspend fun tasks(actor: UUID, circleId: UUID): PlannerOutcome<List<Task>> = db.read { tx ->
        val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@read PlannerOutcome.Err(gate)
        PlannerOutcome.Ok(PlannerStore.openTasks(tx, circleId))
    }

    suspend fun createTask(actor: UUID, circleId: UUID, draft: Task): PlannerOutcome<PlannerFanOut<Task>> = db.transaction { tx ->
        val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)
        val id = UUID.fromString(draft.id.value)
        PlannerStore.getTask(tx, id)?.let { existing ->
            // A retry answers with the task it made. An id from another circle answers nothing about it:
            // this used to return that circle's task to whoever posted its id here (2026-11-24).
            if (existing.circleId.value != circleId.toString()) return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.TASK_NOT_FOUND))
            return@transaction PlannerOutcome.Ok(taskFanOut(tx, existing, circleId, actor))
        }
        assigneeProblem(tx, circleId, draft.assignment)?.let { return@transaction PlannerOutcome.Err(it) }
        PlannerStore.insertTask(tx, draft)
        notifyAssigned(tx, circleId, actor, before = Assignment.Unassigned, after = draft.assignment)
        PlannerOutcome.Ok(taskFanOut(tx, PlannerStore.getTask(tx, id)!!, circleId, actor))
    }

    /**
     * Ticks a task off. Idempotent: two people in a family tapping the same checkbox is ordinary,
     * and the second tap must not re-attribute or undo the first.
     */
    suspend fun completeTask(actor: UUID, taskId: UUID, completed: Boolean): PlannerOutcome<PlannerFanOut<Task>> = db.transaction { tx ->
        val now = clock.instant()
        val task = PlannerStore.getTask(tx, taskId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.TASK_NOT_FOUND))
        val circleId = UUID.fromString(task.circleId.value)
        val gate = authorize(tx, actor, Action.CompleteTask, taskResource(task))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val next = if (completed) task.complete(AccountId(actor.toString()), now) else task.reopen(now)
        if (next !== task) PlannerStore.updateTask(tx, next, expectedUpdatedAt = null)
        PlannerOutcome.Ok(taskFanOut(tx, PlannerStore.getTask(tx, taskId)!!, circleId, actor))
    }

    suspend fun updateTask(
        actor: UUID,
        taskId: UUID,
        ifUnchangedSince: Instant?,
        edit: (Task) -> Task
    ): PlannerOutcome<PlannerFanOut<Task>> = db.transaction { tx ->
        val now = clock.instant()
        val task = PlannerStore.getTask(tx, taskId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.TASK_NOT_FOUND))
        val circleId = UUID.fromString(task.circleId.value)
        val gate = authorize(tx, actor, Action.ManageTask, taskResource(task))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)

        val updated = runCatching { edit(task).copy(updatedAt = now) }.getOrElse {
            return@transaction invalid("Malformed", it.message ?: "That change is not valid.")
        }
        if (updated.assignment != task.assignment) assigneeProblem(tx, circleId, updated.assignment)?.let { return@transaction PlannerOutcome.Err(it) }
        if (!PlannerStore.updateTask(tx, updated, ifUnchangedSince)) {
            return@transaction PlannerOutcome.Err(PlannerFailure.Stale)
        }
        notifyAssigned(tx, circleId, actor, before = task.assignment, after = updated.assignment)
        PlannerOutcome.Ok(taskFanOut(tx, PlannerStore.getTask(tx, taskId)!!, circleId, actor))
    }

    /** Something can only be given to somebody who is in the circle to do it. */
    private fun assigneeProblem(tx: Tx, circleId: UUID, assignment: Assignment): PlannerFailure? {
        val who = (assignment as? Assignment.Member)?.accountId?.value ?: return null
        val account = runCatching { UUID.fromString(who) }.getOrNull() ?: return PlannerFailure.Denied(PlannerReasons.NOT_A_MEMBER)
        val membership = CircleStore.getMembership(tx, circleId, account)
        return if (membership?.state == MembershipState.Active) null else PlannerFailure.Denied(PlannerReasons.NOT_A_MEMBER)
    }

    /** Tells the person a task was just given to, unless they gave it to themselves or already had it. */
    private fun notifyAssigned(tx: Tx, circleId: UUID, actor: UUID, before: Assignment, after: Assignment) {
        val who = (after as? Assignment.Member)?.accountId?.value?.let { UUID.fromString(it) } ?: return
        if (who == actor || after == before) return
        notify(tx, PlannerPushEvents.TASK_ASSIGNED, circleId, circleId.toString(), setOf(who))
    }

    suspend fun deleteTask(actor: UUID, taskId: UUID): PlannerOutcome<PlannerFanOut<TaskId>> = db.transaction { tx ->
        val task = PlannerStore.getTask(tx, taskId, forUpdate = true)
            ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.TASK_NOT_FOUND))
        val circleId = UUID.fromString(task.circleId.value)
        val gate = authorize(tx, actor, Action.ManageTask, taskResource(task))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)
        PlannerStore.deleteTask(tx, taskId)
        PlannerOutcome.Ok(PlannerFanOut(task.id, circleId, recipients(tx, circleId, actor)))
    }

    // ---- shopping, birthdays, announcements ---------------------------------------------------------

    suspend fun lists(actor: UUID, circleId: UUID): PlannerOutcome<List<com.cirava.app.domain.planner.ShoppingList>> = db.read { tx ->
        val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@read PlannerOutcome.Err(gate)
        PlannerOutcome.Ok(PlannerStore.lists(tx, circleId))
    }

    suspend fun createList(actor: UUID, circleId: UUID, draft: com.cirava.app.domain.planner.ShoppingList): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingList>> =
        db.transaction { tx ->
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(CircleId(circleId.toString())))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            PlannerStore.insertList(tx, draft)
            val list = PlannerStore.getList(tx, UUID.fromString(draft.id.value))!!
            // As for a task: an id from another circle answers nothing about it.
            if (list.circleId.value != circleId.toString()) return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.LIST_NOT_FOUND))
            PlannerOutcome.Ok(PlannerFanOut(list, circleId, recipients(tx, circleId, actor)))
        }

    /** Renames a list, for anybody who keeps it — the same rule as adding to it. */
    suspend fun renameList(actor: UUID, listId: UUID, title: String): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingList>> =
        db.transaction { tx ->
            val list = PlannerStore.getList(tx, listId, forUpdate = true)
                ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.LIST_NOT_FOUND))
            val circleId = UUID.fromString(list.circleId.value)
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            val renamed = runCatching { list.copy(title = title.trim(), updatedAt = clock.instant()) }.getOrElse {
                return@transaction invalid("Malformed", it.message ?: "That name is not valid.")
            }
            PlannerStore.renameList(tx, renamed)
            PlannerOutcome.Ok(PlannerFanOut(renamed, circleId, recipients(tx, circleId, actor)))
        }

    /**
     * Deletes a list and everything on it, for anybody who keeps it: the same people may already take
     * every line off it one by one. Idempotent: one already gone answers Ok(null), so a deletion queued
     * offline and replayed never fails, and an unknown id reveals nothing.
     */
    suspend fun deleteList(actor: UUID, listId: UUID): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingListId>?> =
        db.transaction { tx ->
            val list = PlannerStore.getList(tx, listId, forUpdate = true) ?: return@transaction PlannerOutcome.Ok(null)
            val circleId = UUID.fromString(list.circleId.value)
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            PlannerStore.deleteList(tx, listId)
            PlannerOutcome.Ok(PlannerFanOut(list.id, circleId, recipients(tx, circleId, actor)))
        }

    suspend fun items(actor: UUID, listId: UUID): PlannerOutcome<List<com.cirava.app.domain.planner.ShoppingItem>> = db.read { tx ->
        val list = PlannerStore.getList(tx, listId)
            ?: return@read PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.LIST_NOT_FOUND))
        val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
        if (gate != null) return@read PlannerOutcome.Err(gate)
        PlannerOutcome.Ok(PlannerStore.items(tx, listId))
    }

    suspend fun addItem(actor: UUID, listId: UUID, draft: com.cirava.app.domain.planner.ShoppingItem): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingItem>> =
        db.transaction { tx ->
            val list = PlannerStore.getList(tx, listId)
                ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.LIST_NOT_FOUND))
            val circleId = UUID.fromString(list.circleId.value)
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            val id = UUID.fromString(draft.id.value)
            PlannerStore.getItem(tx, id)?.let { existing ->
                if (existing.listId != list.id) return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.ITEM_NOT_FOUND))
                return@transaction PlannerOutcome.Ok(PlannerFanOut(existing, circleId, recipients(tx, circleId, actor)))
            }
            assigneeProblem(tx, circleId, draft.assignment)?.let { return@transaction PlannerOutcome.Err(it) }
            PlannerStore.insertItem(tx, draft)
            PlannerOutcome.Ok(PlannerFanOut(PlannerStore.getItem(tx, id)!!, circleId, recipients(tx, circleId, actor)))
        }

    /** Ticks an item off, idempotently, for the same reason tasks are: two people in one shop. */
    suspend fun setItemCompleted(actor: UUID, itemId: UUID, completed: Boolean): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingItem>> =
        db.transaction { tx ->
            val now = clock.instant()
            val item = PlannerStore.getItem(tx, itemId, forUpdate = true)
                ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.ITEM_NOT_FOUND))
            val list = PlannerStore.getList(tx, UUID.fromString(item.listId.value))
                ?: return@transaction PlannerOutcome.Err(PlannerFailure.NotFound(PlannerReasons.LIST_NOT_FOUND))
            val circleId = UUID.fromString(list.circleId.value)
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)

            val next = if (completed) item.complete(AccountId(actor.toString()), now) else item.uncomplete(now)
            if (next !== item) PlannerStore.updateItem(tx, next)
            PlannerOutcome.Ok(PlannerFanOut(PlannerStore.getItem(tx, itemId)!!, circleId, recipients(tx, circleId, actor)))
        }

    /**
     * Takes an item off its list, for anybody who may edit the list (the same rule as adding and
     * ticking). Idempotent: an item already gone answers Ok(null), so a removal queued offline and
     * replayed later never fails — and an unknown id reveals nothing about any list.
     */
    suspend fun removeItem(actor: UUID, itemId: UUID): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.ShoppingItemId>?> =
        db.transaction { tx ->
            val item = PlannerStore.getItem(tx, itemId, forUpdate = true) ?: return@transaction PlannerOutcome.Ok(null)
            val list = PlannerStore.getList(tx, UUID.fromString(item.listId.value))
                ?: return@transaction PlannerOutcome.Ok(null)
            val circleId = UUID.fromString(list.circleId.value)
            val gate = authorize(tx, actor, Action.ManageShoppingList, Resource.CircleResource(list.circleId))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            PlannerStore.deleteItem(tx, itemId)
            PlannerOutcome.Ok(PlannerFanOut(item.id, circleId, recipients(tx, circleId, actor)))
        }

    suspend fun birthdays(actor: UUID, circleId: UUID): PlannerOutcome<List<com.cirava.app.domain.planner.Birthday>> = db.read { tx ->
        val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@read PlannerOutcome.Err(gate)
        PlannerOutcome.Ok(PlannerStore.birthdays(tx, circleId))
    }

    suspend fun addBirthday(actor: UUID, circleId: UUID, draft: com.cirava.app.domain.planner.Birthday): PlannerOutcome<PlannerFanOut<com.cirava.app.domain.planner.Birthday>> =
        db.transaction { tx ->
            val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            PlannerStore.insertBirthday(tx, draft)
            PlannerOutcome.Ok(PlannerFanOut(draft, circleId, recipients(tx, circleId, actor)))
        }

    /**
     * Takes a birthday off the circle's list, for any active member — the same rule as adding one, so
     * a mistyped date is not stuck there. Idempotent: one already gone answers Ok(null).
     */
    suspend fun removeBirthday(actor: UUID, birthdayId: UUID): PlannerOutcome<PlannerFanOut<UUID>?> = db.transaction { tx ->
        val circleId = tx.queryOne("SELECT circle_id FROM birthdays WHERE id = ? FOR UPDATE", birthdayId) { it.getObject("circle_id", UUID::class.java) }
            ?: return@transaction PlannerOutcome.Ok(null)
        val gate = authorize(tx, actor, Action.ViewPlanner, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@transaction PlannerOutcome.Err(gate)
        PlannerStore.deleteBirthday(tx, birthdayId)
        PlannerOutcome.Ok(PlannerFanOut(birthdayId, circleId, recipients(tx, circleId, actor)))
    }

    /**
     * Takes an announcement down: its author, or whoever may manage the circle (an owner or admin can
     * remove a notice that has stopped being true). "Until removed" needed a way to be removed.
     * Idempotent like the other removals.
     */
    suspend fun removeAnnouncement(actor: UUID, announcementId: UUID): PlannerOutcome<PlannerFanOut<UUID>?> = db.transaction { tx ->
        val row = tx.queryOne("SELECT circle_id, author FROM announcements WHERE id = ? FOR UPDATE", announcementId) {
            it.getObject("circle_id", UUID::class.java) to it.getObject("author", UUID::class.java)
        } ?: return@transaction PlannerOutcome.Ok(null)
        val (circleId, author) = row
        val circle = Resource.CircleResource(CircleId(circleId.toString()))
        val gate = if (author == actor) authorize(tx, actor, Action.ViewAnnouncement, circle) else authorize(tx, actor, Action.UpdateCircle, circle)
        if (gate != null) return@transaction PlannerOutcome.Err(gate)
        PlannerStore.deleteAnnouncement(tx, announcementId)
        PlannerOutcome.Ok(PlannerFanOut(announcementId, circleId, recipients(tx, circleId, actor)))
    }

    suspend fun announcements(actor: UUID, circleId: UUID): PlannerOutcome<List<Announcement>> = db.read { tx ->
        val gate = authorize(tx, actor, Action.ViewAnnouncement, Resource.CircleResource(CircleId(circleId.toString())))
        if (gate != null) return@read PlannerOutcome.Err(gate)
        PlannerOutcome.Ok(PlannerStore.announcements(tx, circleId, clock.instant()))
    }

    suspend fun postAnnouncement(actor: UUID, circleId: UUID, draft: Announcement): PlannerOutcome<PlannerFanOut<Announcement>> =
        db.transaction { tx ->
            val gate = authorize(tx, actor, Action.CreateAnnouncement, Resource.CircleResource(CircleId(circleId.toString())))
            if (gate != null) return@transaction PlannerOutcome.Err(gate)
            val others = recipients(tx, circleId, actor)
            // A retried post (the phone's offline queue replaying it) is the same announcement and
            // rings nobody a second time.
            if (PlannerStore.insertAnnouncement(tx, draft) > 0) {
                notify(tx, PlannerPushEvents.ANNOUNCEMENT_POSTED, circleId, circleId.toString(), others)
            }
            PlannerOutcome.Ok(PlannerFanOut(draft, circleId, others))
        }

    /**
     * Reminds the people coming to anything starting inside [lead].
     *
     * Sent from the server rather than scheduled on the phone (V008): a phone that is off, flat
     * or out of signal when the reminder is due would simply miss it, and an exact Android alarm
     * would mean asking for a permission Cirava has no business holding.
     *
     * Only people who said they intend to be there are reminded, plus the host. Telling somebody
     * who already declined that the thing they declined is starting soon is the kind of notification
     * that teaches people to turn notifications off.
     */
    suspend fun sendDueReminders(lead: Duration = REMINDER_LEAD): List<ReminderDue> = db.transaction { tx ->
        val now = clock.instant()
        PlannerStore.claimDueReminders(tx, now, now.plus(lead)).map { gathering ->
            val id = UUID.fromString(gathering.id.value)
            val attending = PlannerStore.attendees(tx, id)
                .filter { it.rsvp.isAttending }
                .map { UUID.fromString(it.accountId.value) }
                .toSet()
            val due = ReminderDue(
                gathering = gathering,
                circleId = UUID.fromString(gathering.circleId.value),
                recipients = attending + UUID.fromString(gathering.host.value)
            )
            // The reminder used to be a realtime frame only, which reached nobody whose app was
            // closed — the very person a reminder is for. The claim above is in this transaction,
            // so a reminder is pushed exactly once.
            notify(tx, PlannerPushEvents.GATHERING_STARTING_SOON, due.circleId, gathering.id.value, due.recipients)
            due
        }
    }

    data class ReminderDue(val gathering: Gathering, val circleId: UUID, val recipients: Set<UUID>)

    /** Expires shares, drops announcements whose time has passed and long-cancelled gatherings. */
    suspend fun runUpkeep(): PlannerStore.Upkeep = db.transaction { tx ->
        val now = clock.instant()
        PlannerStore.runUpkeep(tx, now, now.minus(cancelledRetention))
    }

    /** A member who leaves keeps nothing attached to them; their assignments return to the circle. */
    suspend fun onMemberLeft(circleId: UUID, accountId: UUID): Int = db.transaction { tx ->
        PlannerStore.unassignMember(tx, circleId, accountId)
    }

    /**
     * Hands a gathering's change to automation — after the transaction, never inside it.
     *
     * A rule acting on a cancellation whose transaction then rolled back would have told a family that
     * dinner was off when it was not. Nothing here branches on what a rule did: whether a gathering
     * cancels must not depend on somebody's automation.
     *
     * One fact per person the gathering is **visible to** — see [audience], which is not the
     * notification fan-out. A fact is about somebody's own evening, so the host is included; an
     * invite-only gathering still reaches only its attendees, so a surprise party does not leak.
     * Candidate selection picks up each person's personal rules alongside the circle's, so one fact
     * per person is enough.
     */
    private suspend fun announce(outcome: PlannerOutcome<PlannerFanOut<GatheringView>>, kind: FactKind) {
        val fan = (outcome as? PlannerOutcome.Ok)?.value ?: return
        val g = fan.value.gathering
        val now = clock.instant()
        // A gathering is cancelled once, so the fact id is the event rather than the moment — which
        // makes a retried cancel idempotent through the execution key rather than through anybody
        // remembering to check.
        emit(g, db.read { tx -> audience(tx, g) }, kind, "gathering:${g.id.value}:${kind.name}", now, null)
    }

    /**
     * The time-based half: gatherings that are about to start, and gatherings that just have.
     *
     * Rides the same five-minute pass as everything else (docs/adr/0046). The lead is the **rule's**,
     * not this scan's: the fact carries how long until the gathering starts and the engine compares
     * that against what each rule asked for, so one scan serves "half an hour before" and "a day
     * before" without either firing at the other's moment.
     *
     * The fact id is the occurrence, not the pass, so a rule fires at the first pass inside its own
     * lead and is `AlreadyExecuted` at every pass after — which is what stops a day-long lead from
     * firing 288 times.
     */
    suspend fun publishGatheringFacts(
        lookAhead: Duration = Duration.ofDays(1),
        justBegan: Duration = Duration.ofMinutes(5)
    ): Int {
        val now = clock.instant()
        // Both windows and all their audiences in one read, rather than a connection per gathering:
        // the publishing itself opens a transaction per fact, so this is the half of the cost that
        // does not have to be paid. The store's own `LIMIT` caps a pass, and it orders by start time,
        // so if a deployment ever exceeds it the gatherings that are served are the nearest ones.
        val work = db.read { tx ->
            val upcoming = PlannerStore.gatheringsStartingBetween(tx, now, now.plus(lookAhead))
            // `justBegan` matches the pass's own cadence. A pass that does not run loses the fact
            // rather than emitting it late, which is correct: "dinner is starting" an hour afterwards
            // is not the event anybody wrote a rule about.
            val begun = PlannerStore.gatheringsStartingBetween(tx, now.minus(justBegan), now)
            val audiences = (upcoming + begun).associateBy({ it.id.value }) { g ->
                audience(tx, g)
            }
            Triple(upcoming, begun, audiences)
        }
        val (upcoming, begun, audiences) = work

        var emitted = 0
        upcoming.forEach { g ->
            emitted += emit(
                g, audiences[g.id.value].orEmpty(), FactKind.GatheringStartingSoon,
                "gathering:${g.id.value}:soon:${g.window.startsAt.epochSecond}", now,
                Duration.between(now, g.window.startsAt)
            )
        }
        begun.forEach { g ->
            emitted += emit(
                g, audiences[g.id.value].orEmpty(), FactKind.GatheringBegan,
                "gathering:${g.id.value}:began:${g.window.startsAt.epochSecond}", now, null
            )
        }
        return emitted
    }

    /**
     * One fact per person, each with **its own** id.
     *
     * The subject is part of the id because a gathering fact is per person (decision 58), and the
     * execution key is `(automation_id, version, fact_id)`. Sharing one id across recipients made
     * those facts collide in that key: a circle rule is a candidate for every member's fact and
     * skips the ones that are not about its own subject, so the first arrival recorded
     * `WrongSubject` and the rule's own fact was then refused as already executed. The rule never
     * ran, and the history said "WrongSubject" — true of the fact it recorded and misleading about
     * the rule. Found by the two-device gate, which is the only thing that sees more than one
     * recipient at a time.
     */
    private suspend fun emit(
        g: Gathering,
        recipients: Set<UUID>,
        kind: FactKind,
        factId: String,
        now: Instant,
        until: Duration?
    ): Int {
        recipients.forEach { who ->
            facts.publish(
                ActivityFact(
                    factId = "$factId:$who", kind = kind, subject = AccountId(who.toString()),
                    circleId = g.circleId, at = now, referenceId = g.id.value
                ),
                untilSubject = until
            )
        }
        return recipients.size
    }

    // ---- plumbing ----------------------------------------------------------------------------------

    private fun gatheringResource(g: Gathering) = Resource.GatheringResource(g.circleId, g.id, g.host)

    private fun taskResource(t: Task) = Resource.TaskResource(t.circleId, t.id, t.creator)

    /**
     * The one place a planner decision is made, and it is made by the evaluator over rows. A
     * refusal comes back as the evaluator's own reason so the wire can name it.
     */
    private fun authorize(
        tx: Tx,
        actor: UUID,
        action: Action,
        resource: Resource,
        gathering: Gathering? = null,
        attendee: Attendee? = null,
        grant: GatheringShareGrant? = null
    ): PlannerFailure? {
        val circleId = resource.circleId?.let { runCatching { UUID.fromString(it.value) }.getOrNull() }
            ?: return PlannerFailure.NotFound(PlannerReasons.GATHERING_NOT_FOUND)
        val target = (resource as? Resource.GatheringAttendeeResource)?.let { UUID.fromString(it.attendee.value) }
        val base = CircleAuthority.context(tx, circleId, actor, target, clock.instant())
            ?: return PlannerFailure.NotFound(PlannerReasons.NOT_A_MEMBER)
        val context = base.copy(gathering = gathering, attendee = attendee, gatheringGrant = grant)
        return when (val decision = PermissionEvaluator.evaluate(AccountId(actor.toString()), action, resource, context)) {
            is Decision.Allowed -> null
            is Decision.Denied -> PlannerFailure.Denied(decision.reason.name)
        }
    }

    private fun canSee(tx: Tx, actor: UUID, g: Gathering, mine: Attendee?): Boolean =
        authorize(tx, actor, Action.ViewGathering, gatheringResource(g), gathering = g, attendee = mine) == null

    /**
     * May this viewer see this attendee on their way to this gathering?
     *
     * Takes the context rather than fetching one, so the caller can read the rows once for a whole
     * attendee list. The decision is still the evaluator's, still made per attendee, and still
     * made on that attendee's own grant row.
     */
    private fun allowsArrival(
        viewer: UUID,
        attendee: UUID,
        circleId: UUID,
        gathering: Gathering,
        context: AuthorizationContext
    ): Boolean {
        val resource = Resource.GatheringAttendeeResource(
            CircleId(circleId.toString()), gathering.id, AccountId(attendee.toString())
        )
        val decision = PermissionEvaluator.evaluate(
            AccountId(viewer.toString()), Action.ViewGatheringArrival, resource, context
        )
        return decision is Decision.Allowed
    }

    /** The circle's other active members: who a change is worth telling. */
    private fun recipients(tx: Tx, circleId: UUID, actor: UUID): Set<UUID> =
        CircleStore.memberships(tx, circleId)
            .filter { it.state == MembershipState.Active }
            .map { UUID.fromString(it.accountId.value) }
            .filter { it != actor }
            .toSet()

    /**
     * Everyone a gathering is **visible to**, including its host.
     *
     * Deliberately not `PlannerFanOut.recipients`. That is a *notification* list and excludes the
     * actor — correct for "tell everyone else it changed", wrong for a fact, because the person a rule
     * is about is very often the host themself. Using the notification list here meant a one-person
     * circle emitted nothing at all and a cancelled gathering never reached the person who cancelled
     * it, which is exactly what the fact-source tests caught.
     *
     * Visibility still decides: an invite-only gathering is visible to its attendees and its host, so
     * a surprise party does not reach the guest of honour through a fact either.
     */
    private fun audience(tx: Tx, g: Gathering): Set<UUID> =
        if (g.visibility == com.cirava.app.domain.planner.GatheringVisibility.Circle) {
            CircleStore.memberships(tx, UUID.fromString(g.circleId.value))
                .filter { it.state == MembershipState.Active }
                .map { UUID.fromString(it.accountId.value) }
                .toSet()
        } else {
            PlannerStore.attendees(tx, UUID.fromString(g.id.value))
                .map { UUID.fromString(it.accountId.value) }
                .toSet() + UUID.fromString(g.host.value)
        }

    /**
     * Who hears about a change live: everybody it concerns except the person who made it. Until
     * 2026-11-24 it left out the *host* instead, so nobody who hosted saw an answer arrive.
     */
    private fun fanOut(tx: Tx, g: Gathering, circleId: UUID, actor: UUID): PlannerFanOut<GatheringView> {
        val all = PlannerStore.attendees(tx, UUID.fromString(g.id.value))
        return PlannerFanOut(
            GatheringView(g, null, RsvpSummary.of(all)),
            circleId,
            // An invite-only gathering is told only to the people it concerns.
            if (g.visibility == com.cirava.app.domain.planner.GatheringVisibility.Circle) {
                recipients(tx, circleId, actor)
            } else {
                all.map { UUID.fromString(it.accountId.value) }.toSet() + UUID.fromString(g.host.value) - actor
            }
        )
    }

    /**
     * Appends the push for a planner change to the caller's transaction.
     *
     * The recipients travel in the payload because who a change concerns is decided *here*, from the
     * gathering's visibility and its invitations, and the fan-out must not re-derive a planner rule.
     * The fan-out still drops anybody who is no longer an active member by the time it runs. Large
     * circles are split across events so a payload stays a list of identifiers, not a document.
     */
    private fun notify(tx: Tx, eventType: String, circleId: UUID, subject: String, recipients: Set<UUID>) {
        val writer = outbox ?: return
        if (recipients.isEmpty()) return
        recipients.sorted().chunked(PlannerPushEvents.RECIPIENTS_PER_EVENT).forEach { chunk ->
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("circleId", kotlinx.serialization.json.JsonPrimitive(circleId.toString()))
                put("subject", kotlinx.serialization.json.JsonPrimitive(subject))
                put("recipients", kotlinx.serialization.json.JsonArray(chunk.map { kotlinx.serialization.json.JsonPrimitive(it.toString()) }))
            }.toString()
            writer.append(tx, PlannerPushEvents.AGGREGATE, subject, eventType, payload)
        }
    }

    /** Everybody but the person who did it: whoever wrote a task is who most wants to see it ticked. */
    private fun taskFanOut(tx: Tx, t: Task, circleId: UUID, actor: UUID) =
        PlannerFanOut(t, circleId, recipients(tx, circleId, actor))

    private fun <T> invalid(reason: String, message: String): PlannerOutcome<T> =
        PlannerOutcome.Err(PlannerFailure.Invalid(reason, message))

    companion object {
        /**
         * How far ahead a reminder goes out. One hour is enough to leave for most things and short
         * enough that it is still relevant; "leave by" advice needs a route and belongs with the
         * trip flow, not here.
         */
        val REMINDER_LEAD: Duration = Duration.ofHours(1)
    }
}

/**
 * The outbox events a planner change produces, and the push target each becomes.
 *
 * Identifiers only, like every outbox payload: the circle, the gathering (or the circle again, for
 * an announcement) and who should hear it. Never a title, a venue or an announcement's words.
 */
object PlannerPushEvents {
    const val AGGREGATE = "Planner"
    const val GATHERING_CREATED = "GatheringCreated"
    const val GATHERING_INVITED = "GatheringInvited"
    const val GATHERING_CHANGED = "GatheringChanged"
    const val GATHERING_CANCELLED = "GatheringCancelled"
    const val GATHERING_STARTING_SOON = "GatheringStartingSoon"
    const val ANNOUNCEMENT_POSTED = "AnnouncementPosted"
    const val TASK_ASSIGNED = "TaskAssigned"

    /** ~40 characters each: a hundred keeps a payload well inside the outbox's 8 KiB bound. */
    const val RECIPIENTS_PER_EVENT = 100

    /** The wake-up target for an event type; null for a type this version does not push. */
    fun targetFor(eventType: String): String? = when (eventType) {
        GATHERING_CREATED, GATHERING_INVITED -> com.cirava.contract.v1.PushKeys.TARGET_GATHERING_INVITED
        GATHERING_CHANGED -> com.cirava.contract.v1.PushKeys.TARGET_GATHERING_CHANGED
        GATHERING_CANCELLED -> com.cirava.contract.v1.PushKeys.TARGET_GATHERING_CANCELLED
        GATHERING_STARTING_SOON -> com.cirava.contract.v1.PushKeys.TARGET_GATHERING_SOON
        ANNOUNCEMENT_POSTED -> com.cirava.contract.v1.PushKeys.TARGET_ANNOUNCEMENT
        TASK_ASSIGNED -> com.cirava.contract.v1.PushKeys.TARGET_TASK_ASSIGNED
        else -> null
    }
}
