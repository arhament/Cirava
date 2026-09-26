package com.cirava.backend.trips

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.navigation.EtaSnapshot
import com.cirava.app.domain.navigation.EtaSource
import com.cirava.app.domain.navigation.TravelMode
import com.cirava.app.domain.navigation.TripGrantId
import com.cirava.app.domain.navigation.TripGrantState
import com.cirava.app.domain.navigation.TripId
import com.cirava.app.domain.navigation.TripShareGrant
import com.cirava.app.domain.navigation.TripState
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The server's view of a trip: a destination *label*, a state and an ETA, and nothing
 * geometric (docs/adr/0043, V006). Narrower than the app's `Trip` on purpose — the app's
 * carries the destination coordinate and the encoded route, and neither is ever sent, so
 * this type has nowhere to put them.
 */
data class TripRow(
    val id: TripId,
    val accountId: AccountId,
    val state: TripState,
    val mode: TravelMode,
    val destinationLabel: String,
    val startedAt: Instant,
    val updatedAt: Instant,
    val endedAt: Instant? = null,
    val etaAt: Instant? = null,
    val etaSource: EtaSource? = null,
    val etaComputedAt: Instant? = null,
    val remainingSeconds: Int? = null,
    val remainingMeters: Int? = null,
    val progressFraction: Float? = null,
    /**
     * The gathering this trip is to, when the traveller said it was one (docs/adr/0044, V009).
     * Read by the planner to answer "is this attendee on their way"; never put on the wire.
     */
    val gatheringId: UUID? = null
) {
    /**
     * This row's ETA as the domain's own type, or null when there is none.
     *
     * The three ETA columns are all-or-nothing by table CHECK, so a snapshot either exists
     * whole or does not exist — which is the point of [com.cirava.app.domain.navigation.EtaSnapshot]:
     * an arrival time always travels with the moment it was worked out, so a reader can be told
     * its age instead of being shown a stale number as though it were current.
     */
    fun etaSnapshot(): EtaSnapshot? {
        val arrivalAt = etaAt ?: return null
        val computedAt = etaComputedAt ?: return null
        val source = etaSource ?: return null
        val remaining = remainingSeconds?.let { Duration.ofSeconds(it.toLong()) }
            ?: Duration.between(computedAt, arrivalAt)
        return EtaSnapshot(
            arrivalAt = arrivalAt,
            computedAt = computedAt,
            source = source,
            remaining = if (remaining.isNegative) Duration.ZERO else remaining
        )
    }

    /** The label is the only free text here, so it is the only thing worth keeping out of a log line. */
    override fun toString(): String =
        "TripRow(id=${id.value}, state=$state, mode=$mode, eta=${etaAt != null})"
}

object TripStore {

    // ---- trips ----------------------------------------------------------------------------------------------------

    fun getTrip(tx: Tx, id: UUID, forUpdate: Boolean = false): TripRow? =
        tx.queryOne("SELECT * FROM trips WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toTrip() }

    /**
     * Writes the traveller's own report of their trip. One row per trip, replaced in place:
     * a trip is a live thing, not an append-only trail, and keeping every intermediate ETA
     * would build exactly the history this design refuses to keep.
     */
    fun upsertTrip(tx: Tx, t: TripRow) {
        tx.execute(
            """
            INSERT INTO trips (id, account_id, state, travel_mode, destination_label, started_at, updated_at, ended_at,
                               eta_at, eta_source, eta_computed_at, remaining_seconds, remaining_meters, progress_fraction,
                               gathering_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                state = excluded.state, travel_mode = excluded.travel_mode, destination_label = excluded.destination_label,
                updated_at = excluded.updated_at, ended_at = excluded.ended_at, eta_at = excluded.eta_at,
                eta_source = excluded.eta_source, eta_computed_at = excluded.eta_computed_at,
                remaining_seconds = excluded.remaining_seconds, remaining_meters = excluded.remaining_meters,
                progress_fraction = excluded.progress_fraction,
                -- Only ever set, never cleared: a progress report carries no gathering, and a
                -- trip that stopped saying which event it was for would vanish from that
                -- gathering's screen halfway through the journey.
                gathering_id = coalesce(excluded.gathering_id, trips.gathering_id)
            WHERE trips.updated_at <= excluded.updated_at
            """.trimIndent(),
            UUID.fromString(t.id.value), UUID.fromString(t.accountId.value), t.state, t.mode, t.destinationLabel,
            t.startedAt, t.updatedAt, t.endedAt, t.etaAt, t.etaSource, t.etaComputedAt,
            t.remainingSeconds, t.remainingMeters, t.progressFraction, t.gatheringId
        )
    }

    /** The trips of a set of travellers that are still under way. The caller has already decided who may be seen. */
    fun liveTripsOf(tx: Tx, accountIds: Collection<UUID>): List<TripRow> {
        if (accountIds.isEmpty()) return emptyList()
        val array = tx.connection.createArrayOf("uuid", accountIds.toTypedArray())
        return tx.query(
            "SELECT * FROM trips WHERE account_id = ANY(?) AND ended_at IS NULL ORDER BY started_at DESC", array
        ) { it.toTrip() }
    }

    /**
     * The trips these people declared were to this gathering — one each, and the one that
     * answers the question (docs/adr/0044).
     *
     * Ended trips are included, because "arrived" is a finished trip and dropping them would
     * turn arrival back into "hasn't set off". Where somebody has more than one, a live trip
     * wins: they may have given up on a first attempt and started again, and what the
     * gathering should say is what is happening now, not what happened earlier.
     *
     * The caller has already decided who may be seen; this query narrows, it never decides.
     */
    fun tripsToGathering(tx: Tx, gatheringId: UUID, accountIds: Collection<UUID>): Map<UUID, TripRow> {
        if (accountIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", accountIds.toTypedArray())
        val rows = tx.query(
            """
            SELECT * FROM trips
            WHERE gathering_id = ? AND account_id = ANY(?)
            ORDER BY (ended_at IS NULL) DESC, started_at DESC
            """.trimIndent(),
            gatheringId, array
        ) { it.toTrip() }
        // The ordering above put the one that answers first, so the first per account wins.
        val out = LinkedHashMap<UUID, TripRow>()
        for (row in rows) out.putIfAbsent(UUID.fromString(row.accountId.value), row)
        return out
    }

    /**
     * Drops finished trips once they are older than [before]. A trip is not a record of where
     * someone has been; the row exists to answer "where are they now", and afterwards it has
     * no reason to exist (docs/adr/0043). Cascades to its shares.
     */
    fun deleteEnded(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM trips WHERE ended_at IS NOT NULL AND ended_at < ?", before)

    // ---- shares ---------------------------------------------------------------------------------------------------

    /**
     * The share this circle holds for this trip, live or ended. The evaluator, not this
     * query, decides what an ended one means: expiry is computed from `now` by
     * [com.cirava.app.domain.navigation.TripGrantPolicy] and never assumed from the row.
     */
    fun findShare(tx: Tx, tripId: UUID, circleId: UUID): TripShareGrant? =
        tx.queryOne(
            "SELECT * FROM trip_shares WHERE trip_id = ? AND circle_id = ? ORDER BY created_at DESC, id DESC LIMIT 1",
            tripId, circleId
        ) { it.toShare() }

    /** Every live share of one trip: the circles it is currently visible in. */
    fun liveSharesOfTrip(tx: Tx, tripId: UUID): List<TripShareGrant> =
        tx.query("SELECT * FROM trip_shares WHERE trip_id = ? AND state = 'Granted'", tripId) { it.toShare() }

    /** Every live share inside one circle, for a circle snapshot in one read. */
    fun liveSharesIn(tx: Tx, circleId: UUID): List<TripShareGrant> =
        tx.query("SELECT * FROM trip_shares WHERE circle_id = ? AND state = 'Granted'", circleId) { it.toShare() }

    fun insertShare(tx: Tx, g: TripShareGrant) {
        tx.execute(
            "INSERT INTO trip_shares (id, trip_id, circle_id, granter, created_at, expires_at, state, revoked_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.fromString(g.id.value), UUID.fromString(g.tripId.value), UUID.fromString(g.circleId.value),
            UUID.fromString(g.granter.value), g.createdAt, g.expiresAt, g.state, g.revokedAt
        )
    }

    fun updateShareState(tx: Tx, id: UUID, state: TripGrantState, revokedAt: Instant?) {
        tx.execute("UPDATE trip_shares SET state = ?, revoked_at = ? WHERE id = ?", state, revokedAt, id)
    }

    /**
     * Ends every live share of a trip. What "stop sharing" means: the shares end, and the
     * viewer's next read is denied by the evaluator on the row, not filtered by a caller
     * that might forget.
     */
    fun revokeSharesOf(tx: Tx, tripId: UUID, at: Instant): List<TripShareGrant> {
        val live = tx.query("SELECT * FROM trip_shares WHERE trip_id = ? AND state = 'Granted' FOR UPDATE", tripId) { it.toShare() }
        live.forEach { updateShareState(tx, UUID.fromString(it.id.value), TripGrantState.Revoked, at) }
        return live
    }

    /** Marks every live share whose end has passed. Returns the shares affected, for fan-out. */
    fun expireDue(tx: Tx, now: Instant): List<TripShareGrant> {
        val due = tx.query(
            "SELECT * FROM trip_shares WHERE state = 'Granted' AND expires_at IS NOT NULL AND expires_at <= ? FOR UPDATE", now
        ) { it.toShare() }
        due.forEach { tx.execute("UPDATE trip_shares SET state = 'Expired' WHERE id = ?", UUID.fromString(it.id.value)) }
        return due
    }

    // ---- mappers --------------------------------------------------------------------------------------------------

    private fun ResultSet.toTrip() = TripRow(
        id = TripId(getObject("id", UUID::class.java).toString()),
        accountId = AccountId(getObject("account_id", UUID::class.java).toString()),
        state = TripState.valueOf(getString("state")),
        mode = TravelMode.valueOf(getString("travel_mode")),
        destinationLabel = getString("destination_label"),
        startedAt = instant("started_at"),
        updatedAt = instant("updated_at"),
        endedAt = instantOrNull("ended_at"),
        etaAt = instantOrNull("eta_at"),
        etaSource = getString("eta_source")?.let { EtaSource.valueOf(it) },
        etaComputedAt = instantOrNull("eta_computed_at"),
        remainingSeconds = getInt("remaining_seconds").takeUnless { wasNull() },
        remainingMeters = getInt("remaining_meters").takeUnless { wasNull() },
        progressFraction = getFloat("progress_fraction").takeUnless { wasNull() },
        gatheringId = getObject("gathering_id", UUID::class.java)
    )

    private fun ResultSet.toShare() = TripShareGrant(
        id = TripGrantId(getObject("id", UUID::class.java).toString()),
        granter = AccountId(getObject("granter", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        tripId = TripId(getObject("trip_id", UUID::class.java).toString()),
        createdAt = instant("created_at"),
        expiresAt = instantOrNull("expires_at"),
        state = TripGrantState.valueOf(getString("state")),
        revokedAt = instantOrNull("revoked_at")
    )
}
