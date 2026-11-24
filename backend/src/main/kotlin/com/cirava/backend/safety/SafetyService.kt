package com.cirava.backend.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetySessionTransitions
import com.cirava.app.domain.safety.sessionId
import com.cirava.contract.v1.SafetyCauseWire
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.contract.v1.SafetyLimits
import com.cirava.contract.v1.SafetyReasons
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Why a safety call was refused, in the service's own vocabulary; the route maps these to the wire. */
sealed interface SafetyFailure {
    data class Invalid(val reason: String, val message: String) : SafetyFailure
    data class NotFound(val reason: String) : SafetyFailure
    data class Denied(val reason: String) : SafetyFailure

    /** The record has already moved on. Never resolved by forcing it. */
    data class Conflict(val reason: String) : SafetyFailure
}

sealed interface SafetyOutcome<out T> {
    data class Ok<T>(val value: T) : SafetyOutcome<T>
    data class Err(val failure: SafetyFailure) : SafetyOutcome<Nothing>
}

/** A write's result, plus the audience that should hear about it now. */
data class SafetyFanOut<T>(val value: T, val circleId: UUID, val recipients: Set<UUID>)

/**
 * Safety on the server (docs/adr/0045).
 *
 * The domain is **not** redesigned here. `SafetyService` on the device still owns the workflow — a
 * person starts a check-in, confirms it, withdraws it, asks for help — and this holds the copy that
 * lets the rest of the family see it. There is one safety domain and this is its server side, not a
 * second opinion about what a safety record means.
 *
 * Three properties it exists to hold:
 *
 *  - **The audience is worked out here, from circle membership**, and never taken from a client. A
 *    recipient list supplied by a phone is a request, not a fact.
 *  - **Nothing is claimed about a recipient that a recipient did not say.** `Sent` means the server
 *    accepted the alert for that person; `Delivered` needs their device to say so; and
 *    `AwaitingRemoteCapability` is the absence of a row.
 *  - **No coordinate passes through it.** A safety record is identifiers, times and states (ADR
 *    0019). Where somebody is stays the location cloud's question, under its own grant.
 *
 * What it deliberately does not do: escalate, call anybody, decide anything about an emergency, or
 * keep a history of somebody's days. Phase 16 synchronises the workflows that exist and invents none.
 */
private val safetyLog = org.slf4j.LoggerFactory.getLogger(SafetyService::class.java)

class SafetyService(
    private val db: Db,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    /**
     * Where an alert reaches the subject's emergency contacts (Phase 18, 18-C).
     *
     * Nullable and defaulted so a deployment or a test without contacts behaves exactly as it did
     * before — the same courtesy `AutomationFacts` and `TripArrivals` are given, and the reason none
     * of these three integrations can break the service that existed before them.
     */
    private val contacts: EmergencyContactService? = null
) {

    // ---- the subject's own writes -------------------------------------------------------------------

    /**
     * Records a session the subject started. Idempotent on the device's own id, so a retried start
     * finds the session it already made rather than beginning a second check-in.
     */
    /** Whether [subject] has a check-in running (docs/adr/0048: a rule never starts a second). */
    suspend fun hasActiveSession(subject: UUID): Boolean = db.read { tx -> SafetyStore.hasActiveSession(tx, subject) }

    suspend fun startSession(actor: UUID, session: SafetySession): SafetyOutcome<SafetyFanOut<SafetySession>> = db.transaction { tx ->
        val now = clock.instant()
        val circleId = uuid(session.audience.value) ?: return@transaction invalid(SafetyReasons.MALFORMED, "A circle id is a UUID.")
        if (session.subject.value != actor.toString()) {
            // Only the person being checked on may ask to be checked on. The evaluator says the same;
            // this is the shape check that makes the resource honest before it is asked.
            return@transaction SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
        }
        val gate = authorize(tx, actor, Action.StartSafetySession, circleId, actor, now)
        if (gate != null) return@transaction SafetyOutcome.Err(gate)

        val id = uuid(session.id.value) ?: return@transaction invalid(SafetyReasons.MALFORMED, "A session id is a UUID.")
        // What it watches must be storable, or it is refused -- never silently dropped. The store
        // keeps place and trip ids as UUIDs; a malformed one used to become "watches nothing", so a
        // person told their check-in ends on arrival would instead be reported missed after arriving.
        val watchId = when (val w = session.watching) {
            is com.cirava.app.domain.safety.SafetyWatch.ArrivingAtPlace -> w.placeId
            is com.cirava.app.domain.safety.SafetyWatch.Trip -> w.tripId
            null -> null
        }
        if (watchId != null && uuid(watchId) == null) {
            return@transaction invalid(SafetyReasons.MALFORMED, "A watched place or trip is named by its id.")
        }
        val existing = SafetyStore.getSession(tx, id, forUpdate = true)
        if (existing != null) {
            if (existing.subject != session.subject) return@transaction SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
            return@transaction SafetyOutcome.Ok(SafetyFanOut(existing, circleId, audience(tx, circleId, actor)))
        }
        // The deadline is the subject's own, within the bounds the domain sets: a check-in nobody
        // could plausibly keep is not a safety feature.
        val length = java.time.Duration.between(session.createdAt, session.expectedUntil)
        if (length < SafetySession.MIN_DURATION || length > SafetySession.MAX_DURATION) {
            return@transaction invalid(SafetyReasons.MALFORMED, "A check-in runs between five minutes and a day.")
        }
        SafetyStore.upsertSession(tx, session, now)
        outbox.append(
            tx, AGGREGATE_SESSION, id.toString(), "SafetySessionStarted",
            """{"sessionId":"$id","circleId":"$circleId","subjectId":"$actor"}"""
        )
        SafetyOutcome.Ok(SafetyFanOut(SafetyStore.getSession(tx, id)!!, circleId, audience(tx, circleId, actor)))
    }

    /**
     * Moves a session to a terminal state the subject chose: completed, or cancelled.
     *
     * Held to the domain's own transition table, so the server cannot be talked into a session that
     * goes from Missed back to Active — a late "I'm okay" resolves the *alert* a miss created, it
     * never rewrites the session into a completion that did not happen.
     */
    suspend fun endSession(actor: UUID, sessionId: UUID, to: SafetySessionState): SafetyOutcome<SafetyFanOut<SafetySession>> =
        db.transaction { tx ->
            val now = clock.instant()
            val session = SafetyStore.getSession(tx, sessionId, forUpdate = true)
                ?: return@transaction SafetyOutcome.Err(SafetyFailure.NotFound(SafetyReasons.SESSION_NOT_FOUND))
            val circleId = uuid(session.audience.value)!!
            val action = if (to == SafetySessionState.Completed) Action.CompleteSafetySession else Action.CancelSafetySession
            val gate = authorize(tx, actor, action, circleId, uuid(session.subject.value)!!, now)
            if (gate != null) return@transaction SafetyOutcome.Err(gate)
            if (session.state == to) return@transaction SafetyOutcome.Ok(SafetyFanOut(session, circleId, audience(tx, circleId, actor)))
            if (!SafetySessionTransitions.canTransition(session.state, to)) {
                return@transaction SafetyOutcome.Err(SafetyFailure.Conflict(SafetyReasons.INVALID_TRANSITION))
            }
            SafetyStore.upsertSession(tx, session.copy(state = to, endedAt = now), now)
            outbox.append(
                tx, AGGREGATE_SESSION, sessionId.toString(), "SafetySessionEnded",
                """{"sessionId":"$sessionId","circleId":"$circleId","subjectId":"${session.subject.value}","state":"$to"}"""
            )
            SafetyOutcome.Ok(SafetyFanOut(SafetyStore.getSession(tx, sessionId)!!, circleId, audience(tx, circleId, actor)))
        }

    /**
     * The subject arrived somewhere, so any session that was waiting for exactly that ends.
     *
     * ### Why this is driven by a fact rather than by a tap
     *
     * The alternative is the person remembering to press "I'm fine" after they get home, and the
     * failure of that alternative is not neutral: an unclosed check-in raises an alert about nothing,
     * at which point everybody learns that Cirava's alerts mean nothing. Arrival is the completion
     * the product always needed and never had.
     *
     * ### Authorization
     *
     * There is no actor to authorize and that is deliberate — this is the **subject's own** device
     * reporting the subject's own arrival, through `POST /v1/facts`, which already proved who it is
     * and already refuses a kind a device may not publish. The only things this may do are end the
     * subject's own sessions, and it looks them up by subject rather than taking an id from anybody.
     * Nothing here can touch a session belonging to somebody else.
     *
     * ### What it will not do
     *
     * It never resolves an **alert**. If a deadline already passed and somebody was told, arriving
     * closes the session but a person still has to say they are fine — the alert was seen by humans
     * and is theirs to answer. Quietly withdrawing it would teach watchers that alerts evaporate.
     */
    suspend fun onArrivedAtPlace(subject: UUID, placeId: String): List<SafetySession> = db.transaction { tx ->
        val now = clock.instant()
        val place = uuid(placeId) ?: return@transaction emptyList()
        SafetyStore.activeSessionsAwaitingPlace(tx, subject, place, SafetyLimits.MAX_SWEEP).mapNotNull { session ->
            if (!SafetySessionTransitions.canTransition(session.state, SafetySessionState.Completed)) return@mapNotNull null
            val ended = session.copy(state = SafetySessionState.Completed, endedAt = now)
            SafetyStore.upsertSession(tx, ended, now)
            val circleId = uuid(session.audience.value)!!
            // The same event the manual path emits, with its own reason, so a watcher's screen
            // updates identically whether somebody tapped or walked through their own front door.
            outbox.append(
                tx, AGGREGATE_SESSION, session.id.value, "SafetySessionEnded",
                """{"sessionId":"${session.id.value}","circleId":"$circleId","subjectId":"${session.subject.value}","state":"Completed","reason":"Arrived"}"""
            )
            ended
        }
    }

    /**
     * The subject's trip arrived, so any session watching that trip ends (Phase 18, 18-A).
     *
     * The trip system stays the authority on whether somebody arrived — this does not re-derive it
     * from positions, and could not: the trip holds the destination, the route and the ETA, and a
     * second opinion here would be a second trip system.
     *
     * Looked up by trip **and** checked against the subject, because a session is only ever ended by
     * the arrival of the person it is about.
     */
    suspend fun onTripArrived(subject: UUID, tripId: String): List<SafetySession> = db.transaction { tx ->
        val trip = uuid(tripId) ?: return@transaction emptyList()
        SafetyStore.activeSessionsAwaitingTrip(tx, trip, SafetyLimits.MAX_SWEEP).mapNotNull { session ->
            if (session.subject.value != subject.toString()) return@mapNotNull null
            if (!SafetySessionTransitions.canTransition(session.state, SafetySessionState.Completed)) return@mapNotNull null
            val now = clock.instant()
            val ended = session.copy(state = SafetySessionState.Completed, endedAt = now)
            SafetyStore.upsertSession(tx, ended, now)
            val circleId = uuid(session.audience.value)!!
            outbox.append(
                tx, AGGREGATE_SESSION, session.id.value, "SafetySessionEnded",
                """{"sessionId":"${session.id.value}","circleId":"$circleId","subjectId":"${session.subject.value}","state":"Completed","reason":"Arrived"}"""
            )
            ended
        }
    }

    /**
     * Records an alert the subject raised, or the one their missed check-in produced.
     *
     * The delivery row per audience member is written here and says `Sent`: the server has accepted
     * responsibility for carrying it. It becomes `Delivered` only when a device says it arrived.
     */
    suspend fun raiseAlert(actor: UUID, alert: SafetyAlert): SafetyOutcome<SafetyFanOut<SafetyAlert>> = db.transaction { tx ->
        val now = clock.instant()
        val circleId = uuid(alert.audience.value) ?: return@transaction invalid(SafetyReasons.MALFORMED, "A circle id is a UUID.")
        if (alert.subject.value != actor.toString()) {
            return@transaction SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
        }
        // Raising is the subject's own act, which is what `StartSafetySession` already means for this
        // circle: the same standing, asked of the same evaluator.
        val gate = authorize(tx, actor, Action.StartSafetySession, circleId, actor, now)
        if (gate != null) return@transaction SafetyOutcome.Err(gate)

        val id = uuid(alert.id.value) ?: return@transaction invalid(SafetyReasons.MALFORMED, "An alert id is a UUID.")
        SafetyStore.getAlert(tx, id, forUpdate = true)?.let { existing ->
            if (existing.subject != alert.subject) return@transaction SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
            return@transaction SafetyOutcome.Ok(SafetyFanOut(existing, circleId, audience(tx, circleId, actor)))
        }
        // One miss, one alert — whoever noticed it first. The sweep in `runUpkeep` raises its own
        // MissedCheckIn alert under a server id, and the subject's phone, evaluating the same deadline
        // when it next wakes, raises one under *its* id. Idempotency on the alert id alone let both in,
        // so the circle and every emergency contact were told twice about one missed check-in. The
        // phone gets the alert that already exists, and adopts its id when it next reads state.
        // The same rule for a route deviation (docs/adr/0047): one per watched journey, by cause, so a
        // journey can still have both a deviation and, later, a miss.
        alert.cause.sessionId?.let { bound ->
            val sessionId = uuid(bound.value) ?: return@transaction invalid(SafetyReasons.MALFORMED, "A session id is a UUID.")
            SafetyStore.alertForSession(tx, sessionId, SafetyCauseWire.name(alert.cause))?.let { existingId ->
                val existing = SafetyStore.getAlert(tx, existingId, forUpdate = true)!!
                if (existing.subject != alert.subject) return@transaction SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
                return@transaction SafetyOutcome.Ok(SafetyFanOut(existing, circleId, audience(tx, circleId, actor)))
            }
            // A phone that was offline judges the deadline by its own record. If the server already
            // knows the session ended well — she confirmed, cancelled, or arrived and the arrival
            // completed it — then nothing was missed, and raising it would alarm a family about a
            // person who is home. The phone adopts the server's ending when it next reads state.
            val known = SafetyStore.getSession(tx, sessionId)
            if (known != null && (known.state == SafetySessionState.Completed || known.state == SafetySessionState.Cancelled)) {
                return@transaction SafetyOutcome.Err(SafetyFailure.Conflict(SafetyReasons.INVALID_TRANSITION))
            }
            // A deviation is about a journey under way: it names a session the server holds, of this
            // subject, still running. Anything else is not a deviation from anything.
            if (alert.cause is SafetyAlertCause.RouteDeviation) {
                if (known == null || known.subject != alert.subject) return@transaction SafetyOutcome.Err(SafetyFailure.NotFound(SafetyReasons.SESSION_NOT_FOUND))
                if (known.state != SafetySessionState.Active) return@transaction SafetyOutcome.Err(SafetyFailure.Conflict(SafetyReasons.INVALID_TRANSITION))
            }
        }
        SafetyStore.upsertAlert(tx, alert, now)
        val recipients = audience(tx, circleId, actor)
        // Sent, because the server now holds it and will carry it. Not Delivered: nobody has said
        // anything arrived, and saying otherwise here is the one thing this feature must not do.
        recipients.forEach { SafetyStore.setDelivery(tx, id, it, DeliveryStatus.Sent, now) }
        outbox.append(
            tx, AGGREGATE_ALERT, id.toString(), "SafetyAlertOpened",
            """{"alertId":"$id","circleId":"$circleId","subjectId":"$actor"}"""
        )
        SafetyOutcome.Ok(SafetyFanOut(SafetyStore.getAlert(tx, id)!!, circleId, recipients))
    }.also { outcome ->
        // Emergency contacts, **after** the alert is committed (Phase 18, 18-C).
        //
        // After, not inside: carrying a message to a carrier is a network call, and holding a
        // database transaction open across one is how a slow provider becomes a locked table. The
        // commit is the durable part; `escalate` writes its own Pending rows first so a crash
        // between the two is recoverable rather than silent.
        //
        // The circle fan-out above is untouched and still happens first. Contacts are an addition to
        // circle escalation, never a replacement for it.
        escalateToContacts(outcome)
    }

    /**
     * Carries a committed alert to the subject's emergency contacts, if any are eligible.
     *
     * Failure here never fails the alert. The circle has already been told and the record is already
     * durable; an SMS provider having a bad afternoon must not undo that.
     */
    private suspend fun escalateToContacts(outcome: SafetyOutcome<SafetyFanOut<SafetyAlert>>) {
        val service = contacts ?: return
        val alert = (outcome as? SafetyOutcome.Ok)?.value?.value ?: return
        runCatching { service.escalate(alert, subjectName = null) }
            .onFailure { safetyLog.info("safety.contact_escalation_failed alert={} reason={}", alert.id.value, it::class.simpleName) }
    }

    /** The subject says how it ended. Theirs alone: the audience acknowledges, the subject resolves. */
    suspend fun resolveAlert(
        actor: UUID,
        alertId: UUID,
        resolution: com.cirava.app.domain.safety.SafetyAlertResolution
    ): SafetyOutcome<SafetyFanOut<SafetyAlert>> = db.transaction { tx ->
        val now = clock.instant()
        val alert = SafetyStore.getAlert(tx, alertId, forUpdate = true)
            ?: return@transaction SafetyOutcome.Err(SafetyFailure.NotFound(SafetyReasons.ALERT_NOT_FOUND))
        val circleId = uuid(alert.audience.value)!!
        val gate = authorize(tx, actor, Action.ResolveSafetyAlert, circleId, uuid(alert.subject.value)!!, now)
        if (gate != null) return@transaction SafetyOutcome.Err(gate)
        if (alert.state == SafetyAlertState.Resolved) {
            return@transaction SafetyOutcome.Ok(SafetyFanOut(alert, circleId, audience(tx, circleId, actor)))
        }
        SafetyStore.upsertAlert(tx, alert.copy(state = SafetyAlertState.Resolved, resolvedAt = now, resolution = resolution), now)
        outbox.append(
            tx, AGGREGATE_ALERT, alertId.toString(), "SafetyAlertResolved",
            """{"alertId":"$alertId","circleId":"$circleId","subjectId":"${alert.subject.value}","resolution":"$resolution"}"""
        )
        // Whoever was told as an emergency contact is told it is over too: the circle's event does not reach
        // somebody outside the circle, and "asked for help" with nothing after it is a frightening thing to leave.
        EmergencyContactStore.accountsReached(tx, alertId).forEach { account ->
            outbox.append(
                tx, EmergencyContactService.ALERT_AGGREGATE, alertId.toString(), "EmergencyContactAlertResolved",
                """{"alertId":"$alertId","accountId":"$account"}"""
            )
        }
        SafetyOutcome.Ok(SafetyFanOut(SafetyStore.getAlert(tx, alertId)!!, circleId, audience(tx, circleId, actor)))
    }

    // ---- the audience's act -------------------------------------------------------------------------

    /**
     * "I have seen this." The audience's act, and the only one they have.
     *
     * The subject cannot acknowledge their own alarm — the evaluator refuses it as `CannotActOnSelf`,
     * and the domain refuses to construct it — because it would be a record of nobody having looked.
     */
    suspend fun acknowledge(actor: UUID, alertId: UUID): SafetyOutcome<SafetyFanOut<SafetyAlert>> = db.transaction { tx ->
        val now = clock.instant()
        val alert = SafetyStore.getAlert(tx, alertId, forUpdate = true)
            ?: return@transaction SafetyOutcome.Err(SafetyFailure.NotFound(SafetyReasons.ALERT_NOT_FOUND))
        val circleId = uuid(alert.audience.value)!!
        val gate = authorize(tx, actor, Action.AcknowledgeSafetyAlert, circleId, uuid(alert.subject.value)!!, now)
        if (gate != null) return@transaction SafetyOutcome.Err(gate)

        val fresh = SafetyStore.acknowledge(tx, alertId, actor, now)
        // An acknowledgement is also the strongest possible proof that the alert reached a device —
        // somebody read it and said so — so the delivery status becomes `Acknowledged` rather than
        // merely `Delivered`. Set from a real answer, which is the whole rule for this column.
        SafetyStore.setDelivery(tx, alertId, actor, DeliveryStatus.Acknowledged, now)
        if (fresh && alert.state == SafetyAlertState.Open) {
            // Re-read, because `alert` was loaded before the acknowledgement row existed and the
            // domain refuses an `Acknowledged` alert with no acknowledgement in it — correctly: the
            // state and the evidence for it are one fact, and the type will not let them disagree.
            val withAck = SafetyStore.getAlert(tx, alertId)!!
            SafetyStore.upsertAlert(tx, withAck.copy(state = SafetyAlertState.Acknowledged), now)
        }
        if (fresh) {
            outbox.append(
                tx, AGGREGATE_ALERT, alertId.toString(), "SafetyAlertAcknowledged",
                """{"alertId":"$alertId","circleId":"$circleId","subjectId":"${alert.subject.value}","by":"$actor"}"""
            )
        }
        // The subject is told, because an acknowledgement exists for their benefit.
        val subject = uuid(alert.subject.value)!!
        SafetyOutcome.Ok(SafetyFanOut(SafetyStore.getAlert(tx, alertId)!!, circleId, setOf(subject)))
    }

    // ---- reads ---------------------------------------------------------------------------------------

    /** What this reader may see of a circle's safety state: sessions and alerts, bounded, newest first. */
    suspend fun circleSafety(actor: UUID, circleId: UUID): SafetyOutcome<Pair<List<SafetySession>, List<SafetyAlert>>> = db.read { tx ->
        val now = clock.instant()
        // The circle is gated first, and refused rather than answered empty. An empty list would tell
        // somebody who has left "nothing is happening here", which is a claim about a circle they are
        // no longer entitled to make claims about — and is indistinguishable from the truth.
        val gate = CircleAuthority.allows(tx, actor, Action.ViewCircle, Resource.CircleResource(CircleId(circleId.toString())), now)
        if (!gate) return@read SafetyOutcome.Err(SafetyFailure.Denied(SafetyReasons.NOT_THE_SUBJECT))
        val sessions = SafetyStore.sessionsIn(tx, circleId, SafetyLimits.MAX_RECORDS).filter { s ->
            allows(tx, actor, Action.ViewSafety, circleId, uuid(s.subject.value)!!, now)
        }
        val alerts = SafetyStore.alertsIn(tx, circleId, SafetyLimits.MAX_RECORDS).filter { a ->
            allows(tx, actor, Action.ViewSafety, circleId, uuid(a.subject.value)!!, now)
        }
        // Nothing to see is an empty answer, not a refusal: a circle with no safety state and a
        // circle whose safety state is none of this reader's business look the same from outside,
        // which is the point.
        SafetyOutcome.Ok(sessions to alerts)
    }

    // ---- upkeep --------------------------------------------------------------------------------------

    /**
     * Notices deadlines that have passed, and drops records that are old enough to go.
     *
     * The miss is *observed* here, with the time it was noticed rather than the time the deadline
     * passed — the distinction ADR 0019 insists on, and the reason a phone that was off does not make
     * a miss retroactive. The server noticing is new: until now only the subject's own device could,
     * which meant a flat phone meant nobody was told at all.
     */
    suspend fun runUpkeep(retention: java.time.Duration): Upkeep = db.transaction { tx ->
        val now = clock.instant()
        val missed = SafetyStore.sessionsPastDeadline(tx, now, SafetyLimits.MAX_SWEEP).mapNotNull { session ->
            if (!SafetySessionTransitions.canTransition(session.state, SafetySessionState.Missed)) return@mapNotNull null
            SafetyStore.upsertSession(tx, session.copy(state = SafetySessionState.Missed, endedAt = now, missedObservedAt = now), now)
            val circleId = uuid(session.audience.value)!!
            outbox.append(
                tx, AGGREGATE_SESSION, session.id.value, "SafetyCheckInMissed",
                """{"sessionId":"${session.id.value}","circleId":"$circleId","subjectId":"${session.subject.value}"}"""
            )

            // **And raise the alert here, on the server.**
            //
            // This was missing, and its absence was the whole feature failing in the case the
            // feature exists for. `SafetyCheckInMissed` was appended to the outbox and *nothing
            // consumed it*; the only thing that ever created a `MissedCheckIn` alert was the
            // subject's own device, in `SafetyService.reconcileLocked`. So a missed check-in
            // escalated only while the subject's phone was awake and running Cirava — and a phone
            // that is off, flat, or in a pocket somewhere its owner cannot reach is not an edge
            // case here, it is the reason somebody started a check-in.
            //
            // The same shape this project keeps finding: a producer with no consumer. Found by a
            // Phase 18 test that expected the alert a watcher would obviously expect.
            //
            // Idempotent by the session: the sweep can run again, and a second alert for one miss
            // would tell everybody twice.
            if (SafetyStore.alertForSession(tx, uuid(session.id.value)!!) == null) {
                val alertId = UUID.randomUUID()
                val alert = SafetyAlert(
                    id = SafetyAlertId(alertId.toString()),
                    subject = session.subject,
                    audience = session.audience,
                    cause = SafetyAlertCause.MissedCheckIn(session.id),
                    createdAt = now
                )
                SafetyStore.upsertAlert(tx, alert, now)
                // Sent, never Delivered. The server has accepted responsibility for carrying it and
                // nothing has said it arrived; claiming otherwise is the one thing safety must not do.
                audience(tx, circleId, uuid(session.subject.value)!!)
                    .forEach { SafetyStore.setDelivery(tx, alertId, it, DeliveryStatus.Sent, now) }
                outbox.append(
                    tx, AGGREGATE_ALERT, alertId.toString(), "SafetyAlertOpened",
                    """{"alertId":"$alertId","circleId":"$circleId","subjectId":"${session.subject.value}"}"""
                )
            }
            session
        }
        val dropped = SafetyStore.deleteSessionsEndedBefore(tx, now.minus(retention)) +
            SafetyStore.deleteAlertsResolvedBefore(tx, now.minus(retention))
        Upkeep(missed, dropped)
    }.also { upkeep ->
        // The contacts half of the missed-check-in escalation (Phase 18, 18-C).
        //
        // This is the case emergency contacts exist for and the one a circle alone does not cover: a
        // phone that is off, flat, or out of reach cannot tell anybody its owner is overdue, and
        // until the sweep raised the alert itself nobody was told at all. Now the sweep tells the
        // circle *and* the people the subject nominated.
        //
        // Outside the transaction for the same reason as `raiseAlert`: a provider call does not
        // belong inside a database lock. `escalate` is idempotent on the alert, so a sweep that runs
        // again -- which it does, every pass -- re-sends nothing.
        val service = contacts
        if (service != null) {
            for (session in upkeep.missed) {
                val alertId = db.read { tx -> SafetyStore.alertForSession(tx, UUID.fromString(session.id.value)) } ?: continue
                val alert = db.read { tx -> SafetyStore.getAlert(tx, alertId) } ?: continue
                runCatching { service.escalate(alert, subjectName = null) }
                    .onFailure { safetyLog.info("safety.contact_escalation_failed alert={} reason={}", alertId, it::class.simpleName) }
            }
        }
    }

    data class Upkeep(val missed: List<SafetySession>, val dropped: Int)

    // ---- helpers -------------------------------------------------------------------------------------

    /**
     * The audience: the circle's other active members.
     *
     * Derived here, from rows, and never from a list a client sent. "Who may be told" is exactly the
     * kind of decision a compromised phone would like to make for us.
     */
    private fun audience(tx: Tx, circleId: UUID, subject: UUID): Set<UUID> =
        CircleStore.memberships(tx, circleId)
            .filter { it.state == MembershipState.Active }
            .map { UUID.fromString(it.accountId.value) }
            .filter { it != subject }
            .toSet()

    private fun authorize(tx: Tx, actor: UUID, action: Action, circleId: UUID, subject: UUID, now: Instant): SafetyFailure? {
        val context = CircleAuthority.context(tx, circleId, actor, subject, now)
            ?: return SafetyFailure.NotFound(SafetyReasons.SESSION_NOT_FOUND)
        val resource = Resource.SafetyResource(CircleId(circleId.toString()), AccountId(subject.toString()))
        return when (val decision = PermissionEvaluator.evaluate(AccountId(actor.toString()), action, resource, context)) {
            is Decision.Allowed -> null
            is Decision.Denied -> SafetyFailure.Denied(decision.reason.name)
        }
    }

    private fun allows(tx: Tx, actor: UUID, action: Action, circleId: UUID, subject: UUID, now: Instant): Boolean =
        authorize(tx, actor, action, circleId, subject, now) == null

    private companion object {
        const val AGGREGATE_SESSION = "SafetySession"
        const val AGGREGATE_ALERT = "SafetyAlert"
    }

    private fun uuid(raw: String): UUID? = runCatching { UUID.fromString(raw) }.getOrNull()
    private fun <T> invalid(reason: String, message: String): SafetyOutcome<T> =
        SafetyOutcome.Err(SafetyFailure.Invalid(reason, message))
}
