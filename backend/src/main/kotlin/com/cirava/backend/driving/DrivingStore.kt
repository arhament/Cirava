package com.cirava.backend.driving

import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * One drive, as the server keeps it: times, a duration, a distance and how sure the phone was.
 *
 * **No coordinate and no sample.** The device keeps its own record for seven days
 * (`DrivingRetentionPolicy`); this exists so a summary survives a reinstall and can be read by
 * somebody the driver shared with. A summary that carried positions would be a route log wearing a
 * different name (ADR 0025, docs/adr/0046).
 */
data class DrivingSummaryRow(
    /** The device's own id for the drive: a retried upload is the same summary, by primary key. */
    val id: UUID,
    val accountId: UUID,
    val startedAt: Instant,
    val endedAt: Instant,
    /** Observed driving time. Not `endedAt - startedAt`: the phone knows what it slept through. */
    val durationSeconds: Long,
    /** Null when the phone could not measure it honestly. A zero would read as "went nowhere". */
    val distanceMeters: Int?,
    val certainty: String,
    val tripId: UUID?,
    val createdAt: Instant
) {
    /** Times and counts only, so a log line cannot become a routine. */
    override fun toString() =
        "DrivingSummaryRow(id=$id, durationSeconds=$durationSeconds, certainty=$certainty, hasDistance=${distanceMeters != null}, hasTrip=${tripId != null})"
}

/** Totals over a window. Descriptive only: counts and sums of things that happened, never a score. */
data class DrivingTotals(
    val driveCount: Int,
    val totalSeconds: Long,
    val totalMeters: Int?,
    val longestDriveMeters: Int?,
    val longestDriveSeconds: Long?
)

object DrivingStore {

    private const val COLUMNS = "id, account_id, started_at, ended_at, duration_seconds, distance_meters, certainty, trip_id, created_at"

    /**
     * Writes a summary, or does nothing if that drive is already here.
     *
     * `DO NOTHING` rather than an upsert: a drive that has ended does not change, and a second upload
     * of the same id is a retry rather than a correction. Making it a constraint means a phone draining
     * a queue after a tunnel cannot double-count a journey, which is the same guarantee V011 gave
     * messages. Returns true when the row was new, so the caller can tell a creation from a retry.
     */
    fun insert(tx: Tx, row: DrivingSummaryRow): Boolean = tx.execute(
        """INSERT INTO driving_summaries (id, account_id, started_at, ended_at, duration_seconds, distance_meters, certainty, trip_id, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING""",
        row.id, row.accountId, row.startedAt, row.endedAt, row.durationSeconds, row.distanceMeters, row.certainty, row.tripId, row.createdAt
    ) == 1

    /** One person's drives, newest first, bounded. The index is `(account_id, started_at DESC)`. */
    fun history(tx: Tx, accountId: UUID, limit: Int): List<DrivingSummaryRow> =
        tx.query("SELECT $COLUMNS FROM driving_summaries WHERE account_id = ? ORDER BY started_at DESC LIMIT ?", accountId, limit) { it.toRow() }

    fun get(tx: Tx, id: UUID): DrivingSummaryRow? =
        tx.queryOne("SELECT $COLUMNS FROM driving_summaries WHERE id = ?", id) { it.toRow() }

    /**
     * Totals over a window, computed in the database rather than by loading the rows.
     *
     * Not because of this scale, but because "load all driving history" is on the phase brief's list
     * of things not to do, and an aggregate that starts as a `map { }` over a page is how it begins.
     * `SUM(distance_meters)` is null when no drive in the window measured one, which is the honest
     * answer and not a zero.
     */
    fun totals(tx: Tx, accountId: UUID, from: Instant, to: Instant): DrivingTotals = tx.queryOne(
        """SELECT count(*) AS drives, COALESCE(SUM(duration_seconds), 0) AS seconds, SUM(distance_meters) AS meters,
                  MAX(distance_meters) AS longest_m, MAX(duration_seconds) AS longest_s
           FROM driving_summaries WHERE account_id = ? AND started_at >= ? AND started_at < ?""",
        accountId, from, to
    ) { rs ->
        DrivingTotals(
            driveCount = rs.getInt("drives"),
            totalSeconds = rs.getLong("seconds"),
            totalMeters = rs.getObject("meters")?.let { (it as Number).toInt() },
            longestDriveMeters = rs.getObject("longest_m")?.let { (it as Number).toInt() },
            longestDriveSeconds = rs.getObject("longest_s")?.let { (it as Number).toLong() }
        )
    } ?: DrivingTotals(0, 0, null, null, null)

    /** Drops summaries that have finished and aged out. Returns how many went, for the pass's log. */
    fun deleteEndedBefore(tx: Tx, cutoff: Instant): Int =
        tx.execute("DELETE FROM driving_summaries WHERE ended_at < ?", cutoff)

    private fun ResultSet.toRow() = DrivingSummaryRow(
        id = getObject("id", UUID::class.java),
        accountId = getObject("account_id", UUID::class.java),
        startedAt = instant("started_at"),
        endedAt = instant("ended_at"),
        durationSeconds = getLong("duration_seconds"),
        distanceMeters = getObject("distance_meters")?.let { (it as Number).toInt() },
        certainty = getString("certainty"),
        tripId = getObject("trip_id", UUID::class.java),
        createdAt = instantOrNull("created_at") ?: instant("ended_at")
    )
}
