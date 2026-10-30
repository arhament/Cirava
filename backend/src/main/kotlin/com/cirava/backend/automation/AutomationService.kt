package com.cirava.backend.automation

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.automation.Automation
import com.cirava.app.domain.automation.AutomationAction
import com.cirava.app.domain.automation.AutomationEngine
import com.cirava.app.domain.automation.AutomationWire
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.contract.v1.ActionDto
import com.cirava.contract.v1.AutomationDto
import com.cirava.contract.v1.AutomationExecutionDto
import com.cirava.contract.v1.AutomationLimits
import com.cirava.contract.v1.AutomationOutcomes
import com.cirava.contract.v1.AutomationReasons
import com.cirava.contract.v1.ConditionDto
import com.cirava.contract.v1.TriggerDto
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Automation on the server (docs/adr/0046).
 *
 * ## The pipeline, and where authorization really happens
 *
 * `AutomationEngine` decides whether a fact matches and hands back the permission the **action**
 * needs. This service then asks the evaluator for it, records the outcome, and only then dispatches.
 *
 * The dispatch is the part worth reading twice: every action is performed by calling the service that
 * already owns that thing — `PlannerService.createTask`, `PlannerService.postAnnouncement`,
 * `MessagingService.send` — **as the rule's owner**. Those services authorize internally, which means
 * the dispatch physically cannot act unauthorized even if the pre-check above were wrong. The
 * pre-check exists to fail fast and to record *why*; the service's own check is the real gate. Two
 * independent refusals for one decision, which is what "automation is not authorization" has to mean
 * in code rather than in a comment.
 */
class AutomationService(
    private val db: Db,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    /** Supplied rather than constructed, so a test can observe what a rule actually did. */
    private val actions: AutomationActions
) : AutomationFacts {
    private val log = LoggerFactory.getLogger(AutomationService::class.java)
    /** Default discriminator on purpose: see the note in `AutomationContracts`. */
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true; explicitNulls = false }

    sealed interface Failure {
        data class Invalid(val reason: String) : Failure
        data class Denied(val reason: String) : Failure
        data object NotFound : Failure
        data class Conflict(val reason: String) : Failure
    }

    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val failure: Failure) : Outcome<Nothing>
    }

    data class Created(val automation: AutomationDto, val duplicate: Boolean)

    // ---- writing rules ---------------------------------------------------------------------------

    suspend fun create(
        actor: UUID,
        automationId: String,
        circleId: String?,
        subjectId: String?,
        trigger: TriggerDto,
        conditions: List<ConditionDto>,
        action: ActionDto,
        cooldownSeconds: Long?,
        /**
         * The plan's limit on rules (docs/adr/0052): [com.cirava.contract.v1.BillingLimits.FREE_AUTOMATIONS]
         * without Plus, null with it. Only creating is limited; rules a person already has keep running.
         */
        planLimit: Int? = null
    ): Outcome<Created> = db.transaction { tx ->
        val now = clock.instant()
        val id = uuid(automationId) ?: return@transaction invalid(AutomationReasons.MALFORMED)
        val circle = circleId?.let { uuid(it) ?: return@transaction invalid(AutomationReasons.MALFORMED) }
        val subject = subjectId?.let { uuid(it) ?: return@transaction invalid(AutomationReasons.MALFORMED) } ?: actor

        // A retried create is the same rule, answered from what is already stored. Checked before
        // anything else so a retry cannot be refused by a limit the first attempt was under.
        AutomationStore.get(tx, id)?.let { existing ->
            if (existing.owner != actor) return@transaction Outcome.Refused(Failure.Denied(AutomationReasons.NOT_FOUND))
            return@transaction Outcome.Ok(Created(existing.toDto() ?: return@transaction invalid(AutomationReasons.MALFORMED), duplicate = true))
        }

        val rule = AutomationWire.build(
            id = automationId, owner = AccountId(actor.toString()), subject = AccountId(subject.toString()),
            circleId = circle?.let { CircleId(it.toString()) }, trigger = trigger, conditions = conditions,
            action = action, cooldownSeconds = cooldownSeconds, now = now
        ) ?: return@transaction invalid(AutomationReasons.MALFORMED)

        // A circle rule carrying a condition only a device can answer is refused rather than stored
        // and quietly ignored: a rule that drops one of its own conditions does something its author
        // did not ask for (docs/adr/0046).
        if (circle != null && rule.conditions.any(AutomationWire::isDeviceOnly)) {
            return@transaction invalid(AutomationReasons.DEVICE_ONLY_CONDITION)
        }

        val owned = AutomationStore.countForOwner(tx, actor)
        if (owned >= AutomationLimits.MAX_PER_OWNER) {
            return@transaction invalid(AutomationReasons.TOO_MANY)
        }
        if (planLimit != null && owned >= planLimit) {
            return@transaction Outcome.Refused(Failure.Denied(com.cirava.contract.v1.BillingReasons.PLUS_REQUIRED))
        }

        // Creating a rule in a circle needs membership — and the subject must be a member too, since
        // a rule listening to somebody outside the circle could never be authorized to act anyway.
        if (circle != null) {
            authorize(tx, actor, Action.CreateAutomation, Resource.CircleResource(CircleId(circle.toString())), now)
                ?.let { return@transaction Outcome.Refused(Failure.Denied(it)) }
            if (subject != actor) {
                authorize(tx, actor, Action.ViewMembers, Resource.CircleResource(CircleId(circle.toString())), now)
                    ?.let { return@transaction Outcome.Refused(Failure.Denied(it)) }
            }
        }

        val row = rule.toRow(nextEvaluation = nextEvaluationFor(rule, now))
        AutomationStore.insert(tx, row)
        AutomationStore.insertVersion(tx, row.id, row.version, row.definition, row.triggerType, now)
        Outcome.Ok(Created(AutomationWire.encode(rule), duplicate = false))
    }

    /**
     * An edit, guarded by the version it believes it is editing.
     *
     * A stale edit is refused rather than merged, the same decision ADR 0045 made for a message: two
     * phones editing one rule must not silently produce a third rule neither person wrote.
     */
    suspend fun update(
        actor: UUID,
        automationId: String,
        ifVersion: Int,
        trigger: TriggerDto,
        conditions: List<ConditionDto>,
        action: ActionDto,
        cooldownSeconds: Long?
    ): Outcome<AutomationDto> = db.transaction { tx ->
        val now = clock.instant()
        val id = uuid(automationId) ?: return@transaction invalid(AutomationReasons.MALFORMED)
        val existing = AutomationStore.get(tx, id, forUpdate = true) ?: return@transaction Outcome.Refused(Failure.NotFound)

        authorizeOwnership(tx, actor, existing, Action.EditOwnAutomation, now)?.let { return@transaction it }
        if (existing.version != ifVersion) return@transaction Outcome.Refused(Failure.Conflict(AutomationReasons.STALE_EDIT))

        val edited = AutomationWire.build(
            id = automationId, owner = AccountId(existing.owner.toString()), subject = AccountId(existing.subject.toString()),
            circleId = existing.circleId?.let { CircleId(it.toString()) }, trigger = trigger, conditions = conditions,
            action = action, cooldownSeconds = cooldownSeconds, now = existing.createdAt, version = existing.version + 1
        )?.copy(updatedAt = now, enabled = existing.enabled) ?: return@transaction invalid(AutomationReasons.MALFORMED)

        if (existing.circleId != null && edited.conditions.any(AutomationWire::isDeviceOnly)) {
            return@transaction invalid(AutomationReasons.DEVICE_ONLY_CONDITION)
        }

        val row = edited.toRow(nextEvaluation = nextEvaluationFor(edited, now))
        AutomationStore.update(tx, row)
        AutomationStore.insertVersion(tx, row.id, row.version, row.definition, row.triggerType, now)
        Outcome.Ok(AutomationWire.encode(edited))
    }

    suspend fun setEnabled(actor: UUID, automationId: String, enabled: Boolean): Outcome<AutomationDto> = db.transaction { tx ->
        val now = clock.instant()
        val id = uuid(automationId) ?: return@transaction invalid(AutomationReasons.MALFORMED)
        val existing = AutomationStore.get(tx, id, forUpdate = true) ?: return@transaction Outcome.Refused(Failure.NotFound)
        authorizeOwnership(tx, actor, existing, Action.EditOwnAutomation, now)?.let { return@transaction it }
        AutomationStore.setEnabled(tx, id, enabled, now)
        // Enabling is not an edit: the version does not move, so executions already recorded against
        // it stay valid and a fact already acted on is not acted on again.
        Outcome.Ok((AutomationStore.get(tx, id)!!.toDto() ?: return@transaction invalid(AutomationReasons.MALFORMED)))
    }

    suspend fun delete(actor: UUID, automationId: String): Outcome<Unit> = db.transaction { tx ->
        val now = clock.instant()
        val id = uuid(automationId) ?: return@transaction invalid(AutomationReasons.MALFORMED)
        val existing = AutomationStore.get(tx, id, forUpdate = true) ?: return@transaction Outcome.Refused(Failure.NotFound)
        authorizeOwnership(tx, actor, existing, Action.DeleteOwnAutomation, now)?.let { return@transaction it }
        AutomationStore.delete(tx, id)
        Outcome.Ok(Unit)
    }

    // ---- reading ---------------------------------------------------------------------------------

    suspend fun mine(actor: UUID): List<AutomationDto> = db.read { tx ->
        AutomationStore.forOwner(tx, actor).mapNotNull { it.toDto() }
    }

    suspend fun inCircle(actor: UUID, circleId: UUID): Outcome<List<AutomationDto>> = db.read { tx ->
        val now = clock.instant()
        authorize(tx, actor, Action.ViewAutomation, Resource.CircleResource(CircleId(circleId.toString())), now)
            ?.let { return@read Outcome.Refused(Failure.Denied(it)) }
        Outcome.Ok(AutomationStore.forCircle(tx, circleId).mapNotNull { it.toDto() })
    }

    suspend fun executions(actor: UUID, automationId: String, limit: Int?): Outcome<List<AutomationExecutionDto>> = db.read { tx ->
        val now = clock.instant()
        val id = uuid(automationId) ?: return@read invalid(AutomationReasons.MALFORMED)
        val existing = AutomationStore.get(tx, id) ?: return@read Outcome.Refused(Failure.NotFound)
        // The owner always; a circle member through ViewAutomationExecution, because a member who
        // cannot see why their phone buzzed cannot understand their own circle.
        if (existing.owner != actor) {
            val circle = existing.circleId ?: return@read Outcome.Refused(Failure.NotFound)
            authorize(tx, actor, Action.ViewAutomationExecution, Resource.CircleResource(CircleId(circle.toString())), now)
                ?.let { return@read Outcome.Refused(Failure.NotFound) }
        }
        val bounded = (limit ?: AutomationLimits.DEFAULT_HISTORY).coerceIn(1, AutomationLimits.MAX_HISTORY)
        Outcome.Ok(
            AutomationStore.executions(tx, id, bounded).map {
                AutomationExecutionDto(it.automationId.toString(), it.version, it.factId, it.outcome, it.chainId, it.depth, it.at)
            }
        )
    }

    // ---- the pipeline ----------------------------------------------------------------------------

    /**
     * What one fact did. Returned so a caller — and a test — can see every decision rather than only
     * the actions, because a denial is the interesting half.
     */
    data class Handled(val ran: List<UUID> = emptyList(), val skipped: Map<UUID, String> = emptyMap())

    /**
     * Runs a fact through every rule that could match it.
     *
     * The order is the engine's and is not re-litigated here. What this adds is the two things only a
     * server can do: ask the evaluator against current rows, and make the execution record **before**
     * the side effect, so a crash between them loses the action rather than repeating it. Losing one
     * notification is recoverable; sending two is not.
     */
    override suspend fun publish(fact: ActivityFact, untilSubject: java.time.Duration?) {
        onFact(fact, untilSubject)
    }

    /**
     * A fact a device observed about its own account, fanned out over the circles that may see it.
     *
     * The expansion is here rather than on the phone on purpose. `AutomationStore.candidates` matches
     * a circle's rules only when it is told the circle, so somebody had to turn "Ali started driving"
     * into "evaluate Ali's own rules, and the rules in each circle Ali is in". Doing that on the
     * device would mean the device enumerating its own memberships and trusting its own list —
     * membership is server authority, and a device that chose which circles a fact reached could
     * quietly withhold itself from one.
     *
     * Only **Active** memberships count. Invited, Pending and Suspended are not consent: a rule in a
     * circle somebody has been invited to must not fire on their movements before they join.
     *
     * The same `factId` reaches several circles, which is correct and safe — the execution primary
     * key is `(automation_id, version, fact_id)`, so each rule still runs at most once for it.
     */
    suspend fun onDeviceFact(fact: ActivityFact): Handled {
        val subject = uuid(fact.subject.value) ?: return Handled()
        val circles: List<CircleId> = db.read { tx ->
            com.cirava.backend.circles.CircleStore.circlesFor(tx, subject).mapNotNull { circle ->
                val id = uuid(circle.id.value) ?: return@mapNotNull null
                val state = com.cirava.backend.circles.CircleStore.getMembership(tx, id, subject)?.state
                if (state == com.cirava.app.domain.circle.MembershipState.Active) circle.id else null
            }
        }
        // The subject's own rules first (circleId null), then each circle's.
        var ran = emptyList<UUID>()
        var skipped = emptyMap<UUID, String>()
        for (circleId in listOf<CircleId?>(null) + circles) {
            val handled = onFact(fact.copy(circleId = circleId))
            ran = ran + handled.ran
            skipped = skipped + handled.skipped
        }
        return Handled(ran, skipped)
    }

    suspend fun onFact(fact: ActivityFact, untilSubject: java.time.Duration? = null): Handled {
        val now = clock.instant()
        val subject = uuid(fact.subject.value) ?: return Handled()
        val circle = fact.circleId?.let { uuid(it.value) }
        val triggerType = triggerTypeFor(fact)

        // The subject's own activity, read once for the whole fan-out rather than per rule.
        //
        // Added at Checkpoint H: `Observations.activity` was never filled, so every `IsActivity`
        // condition failed closed and any rule carrying "while driving" could be created, listed as
        // enabled, and never fire. The reading has been on `latest_locations` since V014; nothing was
        // missing but this read.
        //
        // Staleness is the subject's own `activity_at`, re-derived here exactly as the location
        // readers re-derive position staleness from `captured_at`. A kept reading is **not** a current
        // one: past [ACTIVITY_FRESH] it is treated as unobserved, which fails the condition closed.
        // A rule that fired on what somebody was doing twenty minutes ago is a rule acting on
        // something that has stopped being true.
        val activity = db.read { tx ->
            com.cirava.backend.location.LocationStore.latest(tx, subject)?.let { row ->
                val at = row.activityAt ?: return@let null
                if (java.time.Duration.between(at, now) > ACTIVITY_FRESH) null
                else runCatching { enumValueOf<com.cirava.app.domain.activity.ActivityKind>(row.activity ?: "") }.getOrNull()
            }
        }

        val planned = db.transaction { tx ->
            AutomationStore.candidates(tx, triggerType, subject, circle).mapNotNull { row ->
                val rule = row.toDomain() ?: return@mapNotNull null
                val observations = AutomationEngine.Observations(
                    // The rest the server does not hold. Battery, charging and a saved place are
                    // refused at creation as device-only, so reaching one here means a rule the device
                    // should have evaluated — and it fails closed, which is correct.
                    activity = activity,
                    lastRunAt = AutomationStore.lastRunAt(tx, row.id),
                    untilSubject = untilSubject,
                    alreadyExecuted = AutomationStore.hasExecuted(tx, row.id, row.version, fact.factId)
                )
                when (val decision = AutomationEngine.decide(rule, fact, observations, now)) {
                    is AutomationEngine.Decision.Skipped -> {
                        // Recorded, not swallowed: "why did nothing happen" has an answer.
                        AutomationStore.recordExecution(tx, execution(rule, fact, decision.reason.name, now))
                        row.id to null
                    }
                    is AutomationEngine.Decision.Run -> {
                        val denial = decision.requires?.let { required ->
                            // The resource the evaluator defines the action against: a check-in is asked
                            // about the circle *and* the person checked on (docs/adr/0048); everything
                            // else about the circle. Asking StartSafetySession of a bare circle is denied.
                            val resource = rule.circleId?.let { circle ->
                                if (required == Action.StartSafetySession) Resource.SafetyResource(circle, rule.owner) else Resource.CircleResource(circle)
                            }
                            if (resource == null) null else authorize(tx, uuid(rule.owner.value)!!, required, resource, now)
                        }
                        if (denial != null) {
                            // The whole point of the two-device gate: the rule existed, the trigger
                            // fired, and the consent it needed was gone. Recorded as denied.
                            AutomationStore.recordExecution(tx, execution(rule, fact, AutomationOutcomes.DENIED, now))
                            row.id to null
                        } else {
                            // The record is made here, inside the transaction, before any side effect.
                            val fresh = AutomationStore.recordExecution(tx, execution(rule, fact, AutomationOutcomes.EXECUTED, now))
                            if (fresh) {
                                AutomationStore.touchCooldown(tx, row.id, now)
                                row.id to rule
                            } else {
                                row.id to null
                            }
                        }
                    }
                }
            }
        }

        val ran = mutableListOf<UUID>()
        planned.forEach { (id, rule) ->
            if (rule == null) return@forEach
            // Dispatched outside the transaction, through the service that owns the thing being done,
            // as the rule's owner. Those services authorize internally, so this cannot act
            // unauthorized even if the pre-check above were wrong.
            runCatching { actions.perform(rule, fact) }
                .onFailure { log.info("automation.action_failed rule={} reason={}", id, it::class.simpleName) }
                .onSuccess { ran += id }
        }
        return Handled(ran = ran)
    }

    /**
     * The scheduled half, on the existing five-minute pass.
     *
     * Bounded and indexed: `next_evaluation_at` is a partial index, so a table of reactive rules costs
     * this nothing. No new timer, no Android loop — a rule about "after 18:00" does not need a tighter
     * cadence than five minutes, and a second scheduler is a second thing to get wrong.
     */
    suspend fun runDue(limit: Int = 200): Int {
        val now = clock.instant()
        val due = db.read { tx -> AutomationStore.due(tx, now, limit) }
        var fired = 0
        due.forEach { row ->
            val rule = row.toDomain() ?: return@forEach
            val fact = ActivityFact(
                factId = "time:${row.id}:${now.epochSecond / 60}",
                kind = com.cirava.app.domain.activity.FactKind.TimeReached,
                subject = rule.subject,
                circleId = rule.circleId,
                at = now
            )
            if (onFact(fact).ran.isNotEmpty()) fired++
            // Rescheduled whatever happened, so a rule that was skipped does not sit due forever.
            db.transaction { tx -> AutomationStore.setNextEvaluation(tx, row.id, nextEvaluationFor(rule, now)) }
        }
        return fired
    }

    /** Execution-record retention, on the same pass. */
    suspend fun runUpkeep(retention: Duration): Int = db.transaction { tx ->
        AutomationStore.deleteExecutionsBefore(tx, clock.instant().minus(retention))
    }

    /**
     * A member left, was removed, or lost the circle: their rules there stop, and so do rules about
     * them (§53).
     *
     * **Disabled rather than deleted**, which is the policy decision: somebody who comes back should
     * find their rules where they left them, and a rule about somebody who left should stop acting
     * rather than vanish without explanation.
     */
    suspend fun onMembershipEnded(circleId: UUID, accountId: UUID): List<UUID> = db.transaction { tx ->
        AutomationStore.disableForMember(tx, circleId, accountId, clock.instant())
    }

    // ---- internals -------------------------------------------------------------------------------

    private fun execution(rule: Automation, fact: ActivityFact, outcome: String, now: Instant) = ExecutionRow(
        automationId = UUID.fromString(rule.id.value),
        version = rule.version,
        factId = fact.factId,
        outcome = outcome,
        chainId = fact.chainId,
        depth = fact.depth,
        at = now
    )

    /** The next moment a time-triggered rule is due, or null for a rule that only reacts to facts. */
    private fun nextEvaluationFor(rule: Automation, now: Instant): Instant? {
        val trigger = rule.trigger as? com.cirava.app.domain.automation.AutomationTrigger.AtTime ?: return null
        val zone = runCatching { java.time.ZoneId.of(trigger.zone) }.getOrNull() ?: java.time.ZoneId.of("UTC")
        var candidate = now.atZone(zone).with(trigger.time)
        if (!candidate.toInstant().isAfter(now)) candidate = candidate.plusDays(1)
        // Walk forward to the next day the rule actually wants. At most seven, since the set is
        // non-empty by construction.
        repeat(7) {
            if (candidate.dayOfWeek in trigger.days) return candidate.toInstant()
            candidate = candidate.plusDays(1)
        }
        return null
    }

    private fun triggerTypeFor(fact: ActivityFact): String = when (fact.kind) {
        com.cirava.app.domain.activity.FactKind.DrivingStarted -> "startsDriving"
        com.cirava.app.domain.activity.FactKind.DrivingEnded -> "stopsDriving"
        com.cirava.app.domain.activity.FactKind.WalkingStarted,
        com.cirava.app.domain.activity.FactKind.CyclingStarted,
        com.cirava.app.domain.activity.FactKind.StationaryDetected -> "becomesActivity"
        com.cirava.app.domain.activity.FactKind.PlaceEntered -> "entersPlace"
        com.cirava.app.domain.activity.FactKind.PlaceLeft -> "leavesPlace"
        com.cirava.app.domain.activity.FactKind.TripStarted -> "tripStarts"
        com.cirava.app.domain.activity.FactKind.TripApproaching -> "tripWithin"
        com.cirava.app.domain.activity.FactKind.TripArrived -> "tripArrives"
        com.cirava.app.domain.activity.FactKind.TripCompleted -> "tripCompletes"
        com.cirava.app.domain.activity.FactKind.GatheringStartingSoon -> "gatheringSoon"
        com.cirava.app.domain.activity.FactKind.GatheringCancelled -> "gatheringCancelled"
        com.cirava.app.domain.activity.FactKind.GatheringBegan -> "gatheringBegins"
        com.cirava.app.domain.activity.FactKind.TimeReached -> "atTime"
    }

    /**
     * `DrivingStarted` also matches a `becomesActivity(Driving)` rule, and the two trigger types are
     * stored separately. So a fact is offered to both names, and the engine refuses the ones that do
     * not actually match.
     */
    private suspend fun alsoAs(fact: ActivityFact): String? = when (fact.kind) {
        com.cirava.app.domain.activity.FactKind.DrivingStarted -> "becomesActivity"
        else -> null
    }

    /** Null when allowed; otherwise the reason code, which is what a client is entitled to see. */
    private fun authorize(tx: Tx, actor: UUID, action: Action, resource: Resource, now: Instant): String? =
        when (val outcome = CircleAuthority.authorize(tx, actor, action, resource, now)) {
            is com.cirava.app.domain.circle.CircleOutcome.Ok -> null
            is com.cirava.app.domain.circle.CircleOutcome.Err -> outcome.error::class.simpleName ?: "Denied"
        }

    /**
     * Ownership, asked of the evaluator rather than compared here.
     *
     * It would be one line to write `row.owner == actor`, and that is exactly the shortcut Phase 16
     * found in messaging: the rule has to be the rule's answer, so the resource carries the owner and
     * the evaluator decides.
     */
    private fun authorizeOwnership(tx: Tx, actor: UUID, row: AutomationRow, action: Action, now: Instant): Outcome<Nothing>? {
        val resource = Resource.AutomationResource(
            circleId = row.circleId?.let { CircleId(it.toString()) },
            automationId = com.cirava.app.domain.automation.AutomationId(row.id.toString()),
            owner = AccountId(row.owner.toString())
        )
        // A **personal** rule has no circle, and `CircleAuthority.authorize` begins by loading one —
        // so routing it there answers `CircleNotFound` for a question that has nothing to do with a
        // circle. Ownership needs no rows at all: the resource carries the owner, and the evaluator
        // decides before its own gate. So it is asked directly, with an empty context.
        //
        // This is the server-side half of decision 37, and it was missing at first: every personal
        // rule was refused 403 by a gate that had no business running (docs/adr/0046).
        val denial = if (row.circleId == null) {
            val decision = com.cirava.app.domain.permission.PermissionEvaluator.evaluate(
                subject = AccountId(actor.toString()),
                action = action,
                resource = resource,
                context = com.cirava.app.domain.permission.AuthorizationContext(circle = null, subjectMembership = null, now = now)
            )
            (decision as? com.cirava.app.domain.permission.Decision.Denied)?.reason?.name
        } else {
            authorize(tx, actor, action, resource, now)
        } ?: return null
        // Reported as absent rather than forbidden: a 403 on a rule id confirms the rule exists, and
        // whose it is, to somebody who guessed. Phase 16's NO_ACCESS_AT_ALL reasoning, reapplied.
        return Outcome.Refused(if (row.owner == actor) Failure.Denied(denial) else Failure.NotFound)
    }

    private fun <T> invalid(reason: String): Outcome<T> = Outcome.Refused(Failure.Invalid(reason))

    private fun uuid(s: String): UUID? = runCatching { UUID.fromString(s) }.getOrNull()

    private fun Automation.toRow(nextEvaluation: Instant?) = AutomationRow(
        id = UUID.fromString(id.value),
        owner = UUID.fromString(owner.value),
        subject = UUID.fromString(subject.value),
        circleId = circleId?.let { UUID.fromString(it.value) },
        triggerType = AutomationWire.triggerType(trigger),
        definition = json.encodeToString(AutomationDto.serializer(), AutomationWire.encode(this)),
        enabled = enabled,
        version = version,
        cooldownSeconds = cooldown.seconds,
        nextEvaluationAt = nextEvaluation,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun AutomationRow.toDto(): AutomationDto? =
        runCatching { json.decodeFromString(AutomationDto.serializer(), definition) }.getOrNull()
            ?.copy(enabled = enabled, version = version, updatedAt = updatedAt)

    private fun AutomationRow.toDomain(): Automation? = toDto()?.let { AutomationWire.decode(it) }

    companion object {
        /**
         * How recent an activity reading has to be to count as what somebody is doing **now**.
         *
         * Five minutes, matching the maintenance pass: long enough that a phone which has gone quiet
         * for one upload interval does not lose a condition, short enough that nothing fires on a
         * journey that has already ended. `ActivityPolicy` bounds the classifier at 90 seconds between
         * samples, so a reading older than this means the phone stopped reporting rather than that the
         * person stopped moving — and the two must not be treated alike.
         */
        private val ACTIVITY_FRESH: java.time.Duration = java.time.Duration.ofMinutes(5)
    }
}

/**
 * What a rule does, as a port.
 *
 * A port rather than a direct dependency for one reason that matters: a test must be able to see
 * **that** an action happened and **which**, and a production implementation must route every action
 * through the service that already owns it. Both are served by this being one method with no return
 * value worth inspecting.
 */
interface AutomationActions {
    suspend fun perform(rule: Automation, fact: ActivityFact)
}
