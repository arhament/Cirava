package com.cirava.backend.trips

import com.cirava.app.domain.activity.ActivityFact
import com.cirava.app.domain.activity.FactKind
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripGrantId
import com.cirava.app.domain.navigation.TripGrantState
import com.cirava.app.domain.navigation.TripId
import com.cirava.app.domain.navigation.TripShareGrant
import com.cirava.app.domain.navigation.TripState
import com.cirava.app.domain.navigation.TripTransitions
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.backend.planner.PlannerStore
import com.cirava.contract.v1.PlannerReasons
import com.cirava.contract.v1.SharedTripDto
import com.cirava.contract.v1.StartTripRequest
import com.cirava.contract.v1.TripLimits
import com.cirava.contract.v1.TripReasons
import com.cirava.contract.v1.UpdateTripRequest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Why a trip call was refused, in the service's own vocabulary; the route maps these to the wire. */
sealed interface TripFailure {
    data class Invalid(val reason: String, val message: String) : TripFailure
    data object NotFound : TripFailure
    data object NotTheTraveller : TripFailure
    data object AlreadyEnded : TripFailure
    data class Denied(val reason: String) : TripFailure
}

sealed interface TripOutcome<out T> {
    data class Ok<T>(val value: T) : TripOutcome<T>
    data class Err(val failure: TripFailure) : TripOutcome<Nothing>
}

/** A write's result, plus who should be told about it right now, per circle. */
data class TripFanOut<T>(val value: T, val viewers: Map<UUID, Set<UUID>>)

/**
 * Trips on the server (docs/adr/0043). Three jobs and no more: hold the live view of a trip
 * its traveller reports, hold the per-trip consent that lets a circle see it, and work out
 * who to tell when either changes.
 *
 * What this service deliberately does not do: plan anything (that is `RouteService`), collect
 * any location (that is the device's own foreground service, publishing to the location cloud
 * under its own grant), or keep any journey history. It never sees a coordinate.
 */
private val tripLog = org.slf4j.LoggerFactory.getLogger(TripService::class.java)

class TripService(
    private val db: Db,
    private val clock: Clock,
    private val retention: Duration = Duration.ofMinutes(TripLimits.COMPLETED_RETENTION_MINUTES),
    /**
     * Where a trip's state changes become automation facts (docs/adr/0046). Defaulted to the no-op,
     * so a deployment or a test without automation behaves exactly as it did before.
     */
    private val facts: com.cirava.backend.automation.AutomationFacts = com.cirava.backend.automation.AutomationFacts.None,
    /**
     * Where a trip's arrival reaches safety (Phase 18, 18-A). Defaulted to the no-op for the same
     * reason [facts] is: a deployment or a test without safety behaves exactly as it did before.
     *
     * A seam rather than a direct call to `SafetyService`, because trips must not know what safety
     * is — the same shape `AutomationFacts` already uses for the same problem, and the reason both
     * are connected in one visible place in `Application`.
     */
    private val arrivals: TripArrivals = TripArrivals.None
) {

    // ---- the traveller's own writes --------------------------------------------------------------------------------

    /**
     * Starts a trip and creates the shares chosen for it. Idempotent on the device's trip id: a
     * retried start finds the existing trip rather than creating a second one, and adds only the
     * shares that are missing.
     */
    suspend fun start(actor: UUID, request: StartTripRequest): TripOutcome<TripFanOut<TripRow>> =
        startInTransaction(actor, request).also { announce(it) }

    private suspend fun startInTransaction(actor: UUID, request: StartTripRequest): TripOutcome<TripFanOut<TripRow>> = db.transaction { tx ->
        val now = clock.instant()
        val tripId = uuid(request.tripId) ?: return@transaction invalid("Malformed", "A trip id is a UUID.")
        val mode = enumOrNull<TravelMode>(request.mode) ?: return@transaction invalid("Malformed", "Unknown travel mode.")
        val label = request.destinationLabel.trim()
        if (label.isEmpty() || label.length > TripLimits.MAX_LABEL_LENGTH) {
            return@transaction invalid("Malformed", "A destination label is 1 to ${TripLimits.MAX_LABEL_LENGTH} characters.")
        }
        if (request.shareWith.size > TripLimits.MAX_SHARE_CIRCLES) {
            return@transaction invalid("Malformed", "A trip is shared with at most ${TripLimits.MAX_SHARE_CIRCLES} circles.")
        }
        val shareUntil = request.shareUntil
        if (shareUntil != null && !shareUntil.isAfter(now)) {
            return@transaction invalid("Malformed", "A share that has already ended cannot be created.")
        }
        // The start time comes from the device, so it is checked against the server's own clock.
        // A start in the future is not merely untidy: the trip could never be ended, because
        // `ended_at >= started_at` would fail on arrival and every report would be a 500.
        if (request.startedAt.isAfter(now.plus(MAX_START_SKEW))) {
            return@transaction invalid("Malformed", "A trip cannot start in the future.")
        }
        if (request.startedAt.isBefore(now.minus(MAX_START_AGE))) {
            return@transaction invalid("Malformed", "That trip started too long ago to begin now.")
        }

        // A trip to a gathering (docs/adr/0044). The traveller declares the link; the server
        // checks they are actually part of that gathering, because a trip claiming to be to an
        // event its traveller was never invited to is not a fact about anything. A gathering
        // they cannot see reads as absent, exactly as the planner reports it, so this call
        // cannot be used to find out whether an invite-only gathering exists.
        //
        // Deliberately no check that the gathering is still on: if it were called off between
        // planning and starting, refusing the *trip* would leave someone unable to set off at
        // all, which is a worse answer than a journey to an event that is no longer happening.
        val gatheringId = request.gatheringId?.let { raw ->
            val id = uuid(raw) ?: return@transaction invalid("Malformed", "A gathering id is a UUID.")
            val gathering = PlannerStore.getGathering(tx, id)
                ?: return@transaction TripOutcome.Err(TripFailure.Denied(PlannerReasons.GATHERING_NOT_FOUND))
            val host = gathering.host.value == actor.toString()
            val invited = PlannerStore.attendee(tx, id, actor) != null
            if (!host && !invited) return@transaction TripOutcome.Err(TripFailure.Denied(PlannerReasons.GATHERING_NOT_FOUND))
            id
        }

        val existing = TripStore.getTrip(tx, tripId, forUpdate = true)
        if (existing != null && existing.accountId.value != actor.toString()) return@transaction TripOutcome.Err(TripFailure.NotTheTraveller)
        if (existing != null && existing.endedAt != null) return@transaction TripOutcome.Err(TripFailure.AlreadyEnded)

        val row = existing ?: TripRow(
            id = TripId(tripId.toString()), accountId = AccountId(actor.toString()), state = TripState.Started,
            mode = mode, destinationLabel = label, startedAt = request.startedAt, updatedAt = now
        )
        TripStore.upsertTrip(tx, row.copy(updatedAt = now, gatheringId = gatheringId ?: row.gatheringId))

        // A share is only created where the traveller is actually an active member; a circle they
        // have left is not theirs to share into.
        for (raw in request.shareWith.distinct()) {
            val circleId = uuid(raw) ?: return@transaction invalid("Malformed", "A circle id is a UUID.")
            val membership = CircleStore.getMembership(tx, circleId, actor)
            if (membership == null || membership.state != MembershipState.Active) {
                return@transaction TripOutcome.Err(TripFailure.Denied(com.cirava.contract.v1.CircleReasons.MEMBERSHIP_NOT_FOUND))
            }
            val already = TripStore.findShare(tx, tripId, circleId)
            if (already != null && already.state == TripGrantState.Granted) continue
            TripStore.insertShare(tx, TripShareGrant(
                id = TripGrantId(UUID.randomUUID().toString()), granter = AccountId(actor.toString()),
                circleId = CircleId(circleId.toString()), tripId = TripId(tripId.toString()),
                createdAt = now, expiresAt = shareUntil
            ))
        }

        val saved = TripStore.getTrip(tx, tripId)!!
        TripOutcome.Ok(TripFanOut(saved, viewersOf(tx, tripId, actor, now)))
    }

    /**
     * The traveller's progress report. The state change is checked against the domain's own
     * transition table, so the server cannot be talked into a trip that goes from Completed back
     * to Active, and a stale report (an older `updatedAt` than the row) is dropped by the upsert.
     */
    suspend fun update(actor: UUID, rawTripId: String, request: UpdateTripRequest): TripOutcome<TripFanOut<TripRow>> =
        updateInTransaction(actor, rawTripId, request).also { announce(it) }

    private suspend fun updateInTransaction(actor: UUID, rawTripId: String, request: UpdateTripRequest): TripOutcome<TripFanOut<TripRow>> = db.transaction { tx ->
        val now = clock.instant()
        val tripId = uuid(rawTripId) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        val state = enumOrNull<TripState>(request.state) ?: return@transaction invalid("Malformed", "Unknown trip state.")
        val etaSource = request.etaSource?.let { enumOrNull<EtaSource>(it) ?: return@transaction invalid("Malformed", "Unknown ETA source.") }
        // Every bound below is also a CHECK on the table. They are restated here so a malformed
        // report is a 400 that names the problem, not a constraint violation surfacing as a 500.
        if ((request.etaAt == null) != (etaSource == null)) return@transaction invalid("Malformed", "An ETA needs both a time and a source.")
        if ((request.etaAt == null) != (request.etaComputedAt == null)) {
            return@transaction invalid("Malformed", "An ETA needs the time it was computed, so its freshness can be judged.")
        }
        request.progressFraction?.let { if (!it.isFinite() || it < 0f || it > 1f) return@transaction invalid("Malformed", "Progress is a fraction between 0 and 1.") }
        request.remainingSeconds?.let { if (it < 0 || it > MAX_REMAINING_SECONDS) return@transaction invalid("Malformed", "Remaining time is out of range.") }
        request.remainingMeters?.let { if (it < 0 || it > MAX_REMAINING_METERS) return@transaction invalid("Malformed", "Remaining distance is out of range.") }

        val existing = TripStore.getTrip(tx, tripId, forUpdate = true) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        if (existing.accountId.value != actor.toString()) return@transaction TripOutcome.Err(TripFailure.NotTheTraveller)
        if (existing.endedAt != null) return@transaction TripOutcome.Err(TripFailure.AlreadyEnded)
        if (state != existing.state && !TripTransitions.canTransition(existing.state, state)) {
            return@transaction invalid(TripReasons.INVALID_TRANSITION, "A trip does not go from ${existing.state} to $state.")
        }

        // Who can see it is worked out *before* the shares end, so the people who were watching are
        // the people who get told it finished.
        val viewers = viewersOf(tx, tripId, actor, now)
        val ended = state.isTerminal
        TripStore.upsertTrip(tx, existing.copy(
            // Belt and braces on top of the start-time check: a trip can always be ended, whatever
            // a clock somewhere did, because an end is never recorded as before its own start.
            state = state, updatedAt = maxOf(request.updatedAt, existing.updatedAt),
            endedAt = if (ended) maxOf(now, existing.startedAt) else null,
            etaAt = request.etaAt, etaSource = etaSource, etaComputedAt = request.etaComputedAt,
            remainingSeconds = request.remainingSeconds, remainingMeters = request.remainingMeters,
            progressFraction = request.progressFraction
        ))
        if (ended) TripStore.revokeSharesOf(tx, tripId, now)
        TripOutcome.Ok(TripFanOut(TripStore.getTrip(tx, tripId)!!, viewers))
    }

    /**
     * Withdraws one circle's view of one trip while the trip continues. The revocation is the
     * row changing state, so the very next read is denied by the evaluator rather than filtered
     * by a caller that might forget to.
     */
    suspend fun revokeShare(actor: UUID, rawTripId: String, rawCircleId: String): TripOutcome<TripFanOut<Unit>> = db.transaction { tx ->
        val now = clock.instant()
        val tripId = uuid(rawTripId) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        val circleId = uuid(rawCircleId) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        val trip = TripStore.getTrip(tx, tripId, forUpdate = true) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        if (trip.accountId.value != actor.toString()) return@transaction TripOutcome.Err(TripFailure.NotTheTraveller)
        val share = TripStore.findShare(tx, tripId, circleId) ?: return@transaction TripOutcome.Err(TripFailure.NotFound)
        val viewers = viewersOf(tx, tripId, actor, now).filterKeys { it == circleId }
        if (share.state == TripGrantState.Granted) {
            TripStore.updateShareState(tx, UUID.fromString(share.id.value), TripGrantState.Revoked, now)
        }
        TripOutcome.Ok(TripFanOut(Unit, viewers))
    }

    // ---- the viewer's read ----------------------------------------------------------------------------------------

    /**
     * The trips one circle currently shows this viewer. Every candidate is put through the
     * evaluator on its own row — the query narrows, it never decides.
     */
    suspend fun circleTrips(actor: UUID, circleId: UUID): List<TripRow> = db.read { tx ->
        val now = clock.instant()
        val shares = TripStore.liveSharesIn(tx, circleId)
        if (shares.isEmpty()) return@read emptyList()
        val travellers = shares.map { UUID.fromString(it.granter.value) }.distinct()
        val live = TripStore.liveTripsOf(tx, travellers).associateBy { it.id.value }
        shares.mapNotNull { share ->
            val trip = live[share.tripId.value] ?: return@mapNotNull null
            val traveller = UUID.fromString(share.granter.value)
            if (traveller == actor) return@mapNotNull null
            if (!allowsView(tx, actor, traveller, circleId, share.tripId, now)) null else trip
        }.distinctBy { it.id.value }
    }

    /** One trip, if this viewer may see it in this circle. */
    suspend fun viewTrip(actor: UUID, circleId: UUID, rawTripId: String): TripOutcome<TripRow> = db.read { tx ->
        val now = clock.instant()
        val tripId = uuid(rawTripId) ?: return@read TripOutcome.Err(TripFailure.NotFound)
        val trip = TripStore.getTrip(tx, tripId) ?: return@read TripOutcome.Err(TripFailure.NotFound)
        val traveller = UUID.fromString(trip.accountId.value)
        if (traveller == actor) return@read TripOutcome.Ok(trip)
        if (!allowsView(tx, actor, traveller, circleId, trip.id, now)) {
            return@read TripOutcome.Err(TripFailure.Denied(TripReasons.NO_TRIP_GRANT))
        }
        TripOutcome.Ok(trip)
    }

    // ---- fan-out and upkeep --------------------------------------------------------------------------------------

    /**
     * Per circle, the active members who may see this trip right now. Built by asking the
     * evaluator about each candidate rather than trusting the share row alone, so a member who
     * left, or a circle that ended, stops being told without any extra bookkeeping.
     */
    fun viewersOf(tx: Tx, tripId: UUID, traveller: UUID, now: Instant): Map<UUID, Set<UUID>> {
        val out = HashMap<UUID, Set<UUID>>()
        for (share in TripStore.liveSharesOfTrip(tx, tripId)) {
            val circleId = UUID.fromString(share.circleId.value)
            val recipients = CircleStore.memberships(tx, circleId)
                .filter { it.state == MembershipState.Active }
                .map { UUID.fromString(it.accountId.value) }
                .filter { it != traveller }
                .filter { allowsView(tx, it, traveller, circleId, share.tripId, now) }
                .toSet()
            if (recipients.isNotEmpty()) out[circleId] = recipients
        }
        return out
    }

    /** Expires shares whose end has passed, and drops trips that finished long enough ago. */
    suspend fun runUpkeep(): Upkeep = db.transaction { tx ->
        val now = clock.instant()
        val expired = TripStore.expireDue(tx, now)
        val dropped = TripStore.deleteEnded(tx, now.minus(retention))
        Upkeep(expired, dropped)
    }

    data class Upkeep(val expired: List<TripShareGrant>, val dropped: Int)

    private fun allowsView(tx: Tx, viewer: UUID, traveller: UUID, circleId: UUID, tripId: TripId, now: Instant): Boolean {
        val trip = runCatching { UUID.fromString(tripId.value) }.getOrNull() ?: return false
        val ctx = CircleAuthority.context(tx, circleId, viewer, traveller, now, trip) ?: return false
        val resource = Resource.TripResource(CircleId(circleId.toString()), AccountId(traveller.toString()), tripId)
        return PermissionEvaluator.evaluate(AccountId(viewer.toString()), Action.ViewTrip, resource, ctx) is Decision.Allowed
    }

    private companion object {
        /** Clock skew a device is forgiven for on the start time; beyond it, the trip is refused. */
        val MAX_START_SKEW: Duration = Duration.ofMinutes(5)

        /** A journey that began a day ago is not one that is starting now. */
        val MAX_START_AGE: Duration = Duration.ofHours(24)

        // The table's own CHECK bounds, restated so the refusal is a 400 rather than a 500.
        const val MAX_REMAINING_SECONDS = 86_400
        const val MAX_REMAINING_METERS = 20_000_000
    }

    /**
     * Hands a trip's state change to automation — after the transaction, never inside it.
     *
     * A rule acting on an event whose transaction then rolled back would have acted on something that
     * never happened, which is the one failure mode worth more than the convenience of a single block.
     * Nothing here branches on what a rule did: a trip's outcome must not depend on somebody's
     * automation.
     *
     * One fact per circle the trip is **actually shared with**: the share is the consent, so the
     * fan-out is already consent-shaped, and candidate selection picks up the traveller's own
     * personal rules alongside that circle's. A trip shared with nobody still emits one fact with no
     * circle, because a rule about my own journey needs no audience. The engine re-checks
     * authorization at execution regardless (§34).
     */
    private suspend fun announce(outcome: TripOutcome<TripFanOut<TripRow>>) {
        val fanOut = (outcome as? TripOutcome.Ok)?.value ?: return
        val trip = fanOut.value
        val now = clock.instant()

        // Safety first, and only for the two states that mean the journey is over. A session
        // watching this trip ends here rather than waiting for its deadline and alarming everybody
        // about somebody who has arrived.
        //
        // `Arriving` counts as well as `Completed`: the state machine draws the line at arrival
        // being confirmed, and a traveller who has arrived but not yet tapped Finish is not somebody
        // a check-in should still be waiting on.
        if (trip.state == TripState.Arriving || trip.state == TripState.Completed) {
            runCatching { arrivals.onTripArrived(trip.accountId, trip.id.value) }
                .onFailure { tripLog.info("trip.safety_arrival_failed reason={}", it::class.simpleName) }
        }
        val remaining = trip.remainingSeconds?.let { Duration.ofSeconds(it.toLong()) }
            ?: trip.etaAt?.let { Duration.between(now, it).takeIf { d -> !d.isNegative } }

        // `Arriving` is arrival being confirmed and `Completed` is arrived: the state machine already
        // draws that line, so the two triggers are not the same moment. Every other state produces no
        // fact — losing location is not arriving, and must never fire a rule that says it was.
        val kind = when (trip.state) {
            TripState.Started -> FactKind.TripStarted
            TripState.Active -> FactKind.TripApproaching
            TripState.Arriving -> FactKind.TripArrived
            TripState.Completed -> FactKind.TripCompleted
            TripState.Planned, TripState.Cancelled, TripState.Abandoned, TripState.Failed -> return
        }
        // A state is reached once, so its fact id is the state — which makes a retried report
        // idempotent through the execution key rather than through anybody remembering to check.
        // An approach is the exception: it is a continuous measurement, so it is bucketed to the
        // minute and bounded by the rule's own cooldown.
        val factId = if (kind == FactKind.TripApproaching) {
            "trip::approaching:"
        } else {
            "trip::"
        }
        if (kind == FactKind.TripApproaching && remaining == null) return

        val circles: List<CircleId?> = fanOut.viewers.keys.map { CircleId(it.toString()) }.ifEmpty { listOf(null) }
        circles.forEach { circleId ->
            facts.publish(
                ActivityFact(
                    factId = factId, kind = kind, subject = trip.accountId,
                    circleId = circleId, at = now, referenceId = trip.id.value
                ),
                untilSubject = remaining
            )
        }
    }

    private fun uuid(raw: String): UUID? = runCatching { UUID.fromString(raw) }.getOrNull()
    private inline fun <reified T : Enum<T>> enumOrNull(raw: String): T? = runCatching { enumValueOf<T>(raw) }.getOrNull()
    private fun <T> invalid(reason: String, message: String): TripOutcome<T> = TripOutcome.Err(TripFailure.Invalid(reason, message))
}

/** The wire shape of a trip row. Nothing is added here that the row does not already hold. */
fun TripRow.toDto(): SharedTripDto = SharedTripDto(
    tripId = id.value,
    accountId = accountId.value,
    state = state.name,
    mode = mode.name,
    destinationLabel = destinationLabel,
    startedAt = startedAt,
    updatedAt = updatedAt,
    etaAt = etaAt,
    etaSource = etaSource?.name,
    etaComputedAt = etaComputedAt,
    remainingSeconds = remainingSeconds,
    remainingMeters = remainingMeters,
    progressFraction = progressFraction
)
