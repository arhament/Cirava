package com.cirava.backend.safety

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.safety.Acknowledgement
import com.cirava.app.domain.safety.DeliveryStatus
import com.cirava.app.domain.safety.SafetyAlert
import com.cirava.app.domain.safety.SafetyAlertCause
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertResolution
import com.cirava.app.domain.safety.SafetyAlertState
import com.cirava.app.domain.safety.SafetySession
import com.cirava.app.domain.safety.SafetySessionId
import com.cirava.app.domain.safety.SafetySessionKind
import com.cirava.app.domain.safety.SafetySessionState
import com.cirava.app.domain.safety.SafetyWatch
import com.cirava.app.domain.safety.sessionId
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SafetyCauseWire
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Safety on the server (V012, docs/adr/0045).
 *
 * The rows are the domain's own types, read back as `SafetySession` and `SafetyAlert` so there is one
 * shape of a safety record in the product rather than a server dialect of it. **No coordinate is
 * stored, read or returned anywhere in this file**, because a safety record is identifiers, times and
 * states (ADR 0019) — where somebody is remains a separate question with a separate consent.
 */
object SafetyStore {

    // ---- sessions ---------------------------------------------------------------------------------

    fun getSession(tx: Tx, id: UUID, forUpdate: Boolean = false): SafetySession? =
        tx.queryOne("SELECT * FROM safety_sessions WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toSession() }

    /**
     * Writes the subject's session. Idempotent on the device's own id: a retried start finds the row
     * it already made rather than starting a second check-in, and a stale report — one whose
     * `updated_at` is behind the row's — is dropped rather than moving a session backwards.
     */
    fun upsertSession(tx: Tx, s: SafetySession, updatedAt: Instant) {
        tx.execute(
            """
            INSERT INTO safety_sessions (id, subject_id, circle_id, kind, journey_label, note, created_at,
                                         expected_until, state, ended_at, missed_observed_at, updated_at,
                                         destination_place_id, trip_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                state = excluded.state, ended_at = excluded.ended_at,
                missed_observed_at = excluded.missed_observed_at, updated_at = excluded.updated_at
            WHERE safety_sessions.updated_at <= excluded.updated_at
            """.trimIndent(),
            UUID.fromString(s.id.value), UUID.fromString(s.subject.value), UUID.fromString(s.audience.value),
            kindName(s.kind), journeyLabel(s.kind), s.note, s.createdAt, s.expectedUntil, s.state.name, s.endedAt, s.missedObservedAt, updatedAt,
            // What it watches is set when the session is created and never updated afterwards: the
            // ON CONFLICT list above moves state only. Changing a session's destination mid-flight
            // would change what "arrived" means for a session somebody is already relying on.
            (s.watching as? SafetyWatch.ArrivingAtPlace)?.let { uuidOrNull(it.placeId) },
            (s.watching as? SafetyWatch.Trip)?.let { uuidOrNull(it.tripId) }
        )
    }

    /**
     * Live sessions this subject is running that are waiting on [placeId].
     *
     * `FOR UPDATE SKIP LOCKED` for the same reason the deadline sweep uses it: an arrival and the
     * sweep can reach the same row in the same instant, and the loser should move on rather than
     * block or double-end it.
     */
    fun activeSessionsAwaitingPlace(tx: Tx, subject: UUID, placeId: UUID, limit: Int): List<SafetySession> =
        tx.query(
            """SELECT * FROM safety_sessions
               WHERE state = 'Active' AND subject_id = ? AND destination_place_id = ?
               ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED""",
            subject, placeId, limit
        ) { it.toSession() }

    /** Live sessions watching [tripId]. */
    fun activeSessionsAwaitingTrip(tx: Tx, tripId: UUID, limit: Int): List<SafetySession> =
        tx.query(
            "SELECT * FROM safety_sessions WHERE state = 'Active' AND trip_id = ? ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED",
            tripId, limit
        ) { it.toSession() }

    /** A text id that is not a uuid is stored as absent rather than throwing: it can never match a row. */
    private fun uuidOrNull(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

    /**
     * The alert a session already raised, if any.
     *
     * The sweep's idempotency. It can run repeatedly — on a retry, on another instance, after a
     * restart — and one missed check-in must tell everybody exactly once. Returns the id only,
     * because the caller is deciding whether to create and does not need the rest.
     */
    /** Whether [subject] has a check-in running now. One at a time, as the phone has always held. */
    fun hasActiveSession(tx: Tx, subject: UUID): Boolean =
        tx.queryOne("SELECT 1 FROM safety_sessions WHERE subject_id = ? AND state = 'Active' LIMIT 1", subject) { true } ?: false

    fun alertForSession(tx: Tx, sessionId: UUID, cause: String = SafetyAlertCauses.MISSED_CHECK_IN): UUID? =
        // By cause as well as session since V020: one watched journey can have both a deviation and
        // a miss, and finding the deviation must not make the sweep believe the miss was raised.
        tx.queryOne("SELECT id FROM safety_alerts WHERE session_id = ? AND cause = ? LIMIT 1", sessionId, cause) {
            it.getObject("id", UUID::class.java)
        }

    /** Sessions in this circle, newest first, bounded. The caller has already decided who may see them. */
    fun sessionsIn(tx: Tx, circleId: UUID, limit: Int): List<SafetySession> =
        tx.query("SELECT * FROM safety_sessions WHERE circle_id = ? ORDER BY created_at DESC LIMIT ?", circleId, limit) { it.toSession() }

    /** Live sessions whose deadline has passed and which nobody has yet recorded as missed. */
    fun sessionsPastDeadline(tx: Tx, now: Instant, limit: Int): List<SafetySession> =
        tx.query(
            "SELECT * FROM safety_sessions WHERE state = 'Active' AND expected_until <= ? ORDER BY expected_until LIMIT ? FOR UPDATE SKIP LOCKED",
            now, limit
        ) { it.toSession() }

    /** Drops sessions that finished before [before]. A safety record is not a history of somebody's days. */
    fun deleteSessionsEndedBefore(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM safety_sessions WHERE ended_at IS NOT NULL AND ended_at < ?", before)

    // ---- alerts -----------------------------------------------------------------------------------

    /**
     * One alert, whole.
     *
     * The acknowledgements are read **before** the alert is constructed, not attached with a `copy`
     * afterwards. The domain refuses an `Acknowledged` alert that holds no acknowledgement — rightly,
     * since the state and the evidence for it are one fact — so an alert assembled in two steps
     * throws halfway through the first one.
     */
    fun getAlert(tx: Tx, id: UUID, forUpdate: Boolean = false): SafetyAlert? {
        val acks = acknowledgements(tx, id)
        val delivered = deliveries(tx, id)
        return tx.queryOne("SELECT * FROM safety_alerts WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) {
            it.toAlert(acks, delivered)
        }
    }

    fun upsertAlert(tx: Tx, a: SafetyAlert, updatedAt: Instant) {
        tx.execute(
            """
            INSERT INTO safety_alerts (id, subject_id, circle_id, cause, session_id, created_at, state,
                                       resolved_at, resolution, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                state = excluded.state, resolved_at = excluded.resolved_at,
                resolution = excluded.resolution, updated_at = excluded.updated_at
            WHERE safety_alerts.updated_at <= excluded.updated_at
            """.trimIndent(),
            UUID.fromString(a.id.value), UUID.fromString(a.subject.value), UUID.fromString(a.audience.value),
            causeName(a.cause), causeSession(a.cause), a.createdAt, a.state.name, a.resolvedAt, a.resolution?.name, updatedAt
        )
    }

    /** Alerts in this circle, newest first, bounded, with their acknowledgements and delivery status. */
    fun alertsIn(tx: Tx, circleId: UUID, limit: Int): List<SafetyAlert> {
        // Two passes over the same page: the ids first, then the alerts built whole. One query per
        // alert would be the obvious shape and the wrong one; assembling with a `copy` afterwards
        // cannot work at all, because the domain refuses a half-built acknowledged alert.
        val ids = tx.query(
            "SELECT id FROM safety_alerts WHERE circle_id = ? ORDER BY created_at DESC LIMIT ?", circleId, limit
        ) { it.getObject("id", UUID::class.java) }
        if (ids.isEmpty()) return emptyList()
        val acks = acknowledgementsFor(tx, ids)
        val delivered = deliveriesFor(tx, ids)
        val array = tx.connection.createArrayOf("uuid", ids.toTypedArray())
        return tx.query("SELECT * FROM safety_alerts WHERE id = ANY(?) ORDER BY created_at DESC", array) { rs ->
            val id = rs.getObject("id", UUID::class.java)
            rs.toAlert(acks[id].orEmpty(), delivered[id].orEmpty())
        }
    }

    fun deleteAlertsResolvedBefore(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM safety_alerts WHERE resolved_at IS NOT NULL AND resolved_at < ?", before)

    // ---- acknowledgement and delivery ---------------------------------------------------------------

    /** "I have seen this." One per person; a repeat changes nothing, which is the domain's own rule. */
    fun acknowledge(tx: Tx, alertId: UUID, accountId: UUID, at: Instant): Boolean =
        tx.execute(
            "INSERT INTO safety_acknowledgements (alert_id, account_id, acknowledged_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            alertId, accountId, at
        ) == 1

    fun acknowledgements(tx: Tx, alertId: UUID): List<Acknowledgement> =
        tx.query("SELECT * FROM safety_acknowledgements WHERE alert_id = ? ORDER BY acknowledged_at", alertId) { it.toAcknowledgement() }

    private fun acknowledgementsFor(tx: Tx, alertIds: Collection<UUID>): Map<UUID, List<Acknowledgement>> {
        if (alertIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", alertIds.toTypedArray())
        return tx.query("SELECT * FROM safety_acknowledgements WHERE alert_id = ANY(?) ORDER BY acknowledged_at", array) {
            it.getObject("alert_id", UUID::class.java) to it.toAcknowledgement()
        }.groupBy({ it.first }, { it.second })
    }

    /**
     * Records what the server actually did for one audience member.
     *
     * Never `AwaitingRemoteCapability`: that state is the *absence* of a row, which says "nothing has
     * been attempted" more honestly than a stored word could.
     */
    fun setDelivery(tx: Tx, alertId: UUID, accountId: UUID, status: DeliveryStatus, at: Instant) {
        require(status != DeliveryStatus.AwaitingRemoteCapability) { "an unattempted delivery is an absent row" }
        tx.execute(
            """
            INSERT INTO safety_deliveries (alert_id, account_id, status, updated_at) VALUES (?, ?, ?, ?)
            ON CONFLICT (alert_id, account_id) DO UPDATE SET status = excluded.status, updated_at = excluded.updated_at
            """.trimIndent(),
            alertId, accountId, status.name, at
        )
    }

    fun deliveries(tx: Tx, alertId: UUID): Map<AccountId, DeliveryStatus> =
        tx.query("SELECT * FROM safety_deliveries WHERE alert_id = ?", alertId) {
            AccountId(it.getObject("account_id", UUID::class.java).toString()) to DeliveryStatus.valueOf(it.getString("status"))
        }.toMap()

    private fun deliveriesFor(tx: Tx, alertIds: Collection<UUID>): Map<UUID, Map<AccountId, DeliveryStatus>> {
        if (alertIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", alertIds.toTypedArray())
        return tx.query("SELECT * FROM safety_deliveries WHERE alert_id = ANY(?)", array) {
            Triple(
                it.getObject("alert_id", UUID::class.java),
                AccountId(it.getObject("account_id", UUID::class.java).toString()),
                DeliveryStatus.valueOf(it.getString("status"))
            )
        }.groupBy({ it.first }, { it.second to it.third }).mapValues { (_, pairs) -> pairs.toMap() }
    }

    // ---- mappers ----------------------------------------------------------------------------------

    /**
     * The two sealed kinds, flattened into a discriminator and the one field each carries.
     *
     * Deliberately not stored as a serialised object: a column per fact is what lets the database
     * hold the invariant — a journey has a label and a check-in does not — instead of trusting
     * whatever wrote the blob.
     */
    private fun kindName(kind: SafetySessionKind) = when (kind) {
        SafetySessionKind.CheckIn -> "CheckIn"
        is SafetySessionKind.Journey -> "Journey"
    }

    private fun journeyLabel(kind: SafetySessionKind) = (kind as? SafetySessionKind.Journey)?.destinationLabel

    private fun readKind(name: String, journeyLabel: String?): SafetySessionKind = when (name) {
        "Journey" -> SafetySessionKind.Journey(journeyLabel ?: error("a stored journey has no label"))
        else -> SafetySessionKind.CheckIn
    }

    private fun causeName(cause: SafetyAlertCause) = SafetyCauseWire.name(cause)

    private fun causeSession(cause: SafetyAlertCause) = cause.sessionId?.let { UUID.fromString(it.value) }

    // A stored cause the code cannot read is an error, never a request for help by default: the old
    // `else -> HelpRequested` would have shown a family the wrong emergency (docs/adr/0047).
    private fun readCause(name: String, sessionId: UUID?): SafetyAlertCause =
        SafetyCauseWire.parse(name, sessionId?.toString()) ?: error("a stored alert has an unreadable cause")

    private fun ResultSet.toSession() = SafetySession(
        id = SafetySessionId(getObject("id", UUID::class.java).toString()),
        subject = AccountId(getObject("subject_id", UUID::class.java).toString()),
        audience = CircleId(getObject("circle_id", UUID::class.java).toString()),
        kind = readKind(getString("kind"), getString("journey_label")),
        note = getString("note"),
        createdAt = instant("created_at"),
        expectedUntil = instant("expected_until"),
        state = SafetySessionState.valueOf(getString("state")),
        endedAt = instantOrNull("ended_at"),
        missedObservedAt = instantOrNull("missed_observed_at"),
        watching = getObject("destination_place_id", UUID::class.java)?.let { SafetyWatch.ArrivingAtPlace(it.toString()) }
            ?: getObject("trip_id", UUID::class.java)?.let { SafetyWatch.Trip(it.toString()) }
    )

    private fun ResultSet.toAlert(
        acknowledgements: List<Acknowledgement>,
        deliveries: Map<AccountId, DeliveryStatus>
    ) = SafetyAlert(
        id = SafetyAlertId(getObject("id", UUID::class.java).toString()),
        subject = AccountId(getObject("subject_id", UUID::class.java).toString()),
        audience = CircleId(getObject("circle_id", UUID::class.java).toString()),
        cause = readCause(getString("cause"), getObject("session_id", UUID::class.java)),
        createdAt = instant("created_at"),
        state = SafetyAlertState.valueOf(getString("state")),
        resolvedAt = instantOrNull("resolved_at"),
        resolution = getString("resolution")?.let { SafetyAlertResolution.valueOf(it) },
        acknowledgements = acknowledgements,
        deliveries = deliveries
    )

    private fun ResultSet.toAcknowledgement() = Acknowledgement(
        by = AccountId(getObject("account_id", UUID::class.java).toString()),
        at = instant("acknowledged_at")
    )
}
