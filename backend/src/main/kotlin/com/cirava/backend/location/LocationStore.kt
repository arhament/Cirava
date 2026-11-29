package com.cirava.backend.location

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** A published point as the server holds it. `receivedAt` is the server's clock. */
data class LatestLocationRow(
    val accountId: UUID,
    val deviceId: String,
    val deviceSeq: Long,
    val capturedAt: Instant,
    val receivedAt: Instant,
    val coordinate: Coordinate,
    val accuracyMeters: Float?,
    val precision: LocationPrecision,
    val source: LocationSource,
    val mocked: Boolean,
    val speedMps: Float?,
    val bearingDegrees: Float?,
    /**
     * What the publishing device concluded it was doing (docs/adr/0046). Null together or not at all:
     * a kind with no certainty reads as confident, and a certainty with no kind means nothing, which
     * is why V014 constrains all three to be present or absent together.
     */
    val activity: String? = null,
    val activityCertainty: String? = null,
    val activityAt: Instant? = null,
    /** The phone's battery, as it said with this point or an earlier one (V026). */
    val batteryPercent: Int? = null,
    val batteryCharging: Boolean? = null,
    val batteryAt: Instant? = null
)

/** Location audit action: actor, subject, scope, time — never a coordinate (docs/adr/0038 §64). */
enum class LocationAuditAction { ShareGranted, ShareRevoked, ShareExpired, PublishingStarted, PublishingStopped, ViewDenied, SubscriptionDenied, HistoryDeleted, HistoryViewed }

/** One trail point as a reader may see it: no device, sequence or source. */
data class HistoryRow(val capturedAt: Instant, val coordinate: Coordinate, val accuracyMeters: Float?, val precision: LocationPrecision)

/**
 * Rows for the location cloud (docs/adr/0038). Coordinates travel as two doubles and
 * live as a PostGIS `geography(Point)`; `ST_Y`/`ST_X` read them back. Nothing here
 * decides anything: the service and the evaluator do.
 */
object LocationStore {

    // ---- grants -------------------------------------------------------------------------------------------------

    fun getGrant(tx: Tx, id: UUID, forUpdate: Boolean = false): LocationShareGrant? =
        tx.queryOne("SELECT * FROM location_grants WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toGrant() }

    /** The live grant for this pair in this circle, if any; expiry is computed by the caller, never here. */
    fun findLiveGrant(tx: Tx, circleId: UUID, granter: UUID, recipient: UUID): LocationShareGrant? =
        tx.queryOne("SELECT * FROM location_grants WHERE circle_id = ? AND granter = ? AND recipient = ? AND state = 'Granted'", circleId, granter, recipient) { it.toGrant() }

    /** The pair's most recent grant in this circle, whatever its state: the evaluator then says *why* a view is denied. */
    fun findLatestGrant(tx: Tx, circleId: UUID, granter: UUID, recipient: UUID): LocationShareGrant? =
        tx.queryOne("SELECT * FROM location_grants WHERE circle_id = ? AND granter = ? AND recipient = ? ORDER BY created_at DESC, id DESC LIMIT 1", circleId, granter, recipient) { it.toGrant() }

    fun liveGrantsBy(tx: Tx, granter: UUID): List<LocationShareGrant> =
        tx.query("SELECT * FROM location_grants WHERE granter = ? AND state = 'Granted' ORDER BY created_at, id", granter) { it.toGrant() }

    fun liveGrantsTo(tx: Tx, recipient: UUID): List<LocationShareGrant> =
        tx.query("SELECT * FROM location_grants WHERE recipient = ? AND state = 'Granted' ORDER BY created_at, id", recipient) { it.toGrant() }

    /** Every live grant inside one circle, for the snapshot's per-member evaluation in one read. */
    fun liveGrantsIn(tx: Tx, circleId: UUID): List<LocationShareGrant> =
        tx.query("SELECT * FROM location_grants WHERE circle_id = ? AND state = 'Granted'", circleId) { it.toGrant() }

    fun insertGrant(tx: Tx, g: LocationShareGrant) {
        tx.execute(
            "INSERT INTO location_grants (id, circle_id, granter, recipient, scope, created_at, expires_at, state, revoked_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.fromString(g.id.value), UUID.fromString(g.circleId.value), UUID.fromString(g.granter.value), UUID.fromString(g.recipient.value),
            g.scope, g.createdAt, g.expiresAt, g.state, g.revokedAt
        )
    }

    fun updateGrantState(tx: Tx, id: UUID, state: GrantState, revokedAt: Instant?) {
        tx.execute("UPDATE location_grants SET state = ?, revoked_at = ? WHERE id = ?", state, revokedAt, id)
    }

    /** Marks every live grant whose end has passed. Returns the granters affected, for audit and fan-out. */
    fun expireDue(tx: Tx, now: Instant): List<LocationShareGrant> {
        val due = tx.query("SELECT * FROM location_grants WHERE state = 'Granted' AND expires_at IS NOT NULL AND expires_at <= ? FOR UPDATE", now) { it.toGrant() }
        due.forEach { tx.execute("UPDATE location_grants SET state = 'Expired' WHERE id = ?", UUID.fromString(it.id.value)) }
        return due
    }

    private fun ResultSet.toGrant() = LocationShareGrant(
        id = GrantId(getObject("id", UUID::class.java).toString()),
        granter = AccountId(getObject("granter", UUID::class.java).toString()),
        recipient = AccountId(getObject("recipient", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        scope = LocationShareScope.valueOf(getString("scope")),
        createdAt = instant("created_at"),
        expiresAt = instantOrNull("expires_at"),
        state = GrantState.valueOf(getString("state")),
        revokedAt = instantOrNull("revoked_at")
    )

    // ---- latest ---------------------------------------------------------------------------------------------------

    private const val LATEST_COLUMNS = "account_id, device_id, device_seq, captured_at, received_at, ST_Y(point::geometry) AS lat, ST_X(point::geometry) AS lon, accuracy_m, precision, source, mocked, speed_mps, bearing_deg, activity, activity_certainty, activity_at, battery_percent, battery_charging, battery_at"

    fun latest(tx: Tx, accountId: UUID, forUpdate: Boolean = false): LatestLocationRow? =
        tx.queryOne("SELECT $LATEST_COLUMNS FROM latest_locations WHERE account_id = ?" + if (forUpdate) " FOR UPDATE" else "", accountId) { it.toLatest() }

    /** The latest points of a set of accounts, in one read. The caller has already decided who may be seen. */
    fun latestFor(tx: Tx, accountIds: Collection<UUID>): Map<UUID, LatestLocationRow> {
        if (accountIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", accountIds.toTypedArray())
        return tx.query("SELECT $LATEST_COLUMNS FROM latest_locations WHERE account_id = ANY(?)", array) { it.toLatest() }.associateBy { it.accountId }
    }

    /** Replaces the row. The monotonic decision (is this newer?) belongs to the service, which read the row `FOR UPDATE`. */
    fun upsertLatest(tx: Tx, row: LatestLocationRow) {
        tx.execute(
            // Activity uses COALESCE rather than EXCLUDED: an upload that could not classify — no
            // speed, an approximate fix, a mocked location — must not erase the last thing the phone
            // *did* know. The reader re-derives staleness from activity_at, exactly as it already does
            // for the position from captured_at, so a kept activity cannot be mistaken for a current
            // one (docs/adr/0046).
            """INSERT INTO latest_locations (account_id, device_id, device_seq, captured_at, received_at, point, accuracy_m, precision, source, mocked, speed_mps, bearing_deg, activity, activity_certainty, activity_at, battery_percent, battery_charging, battery_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (account_id) DO UPDATE SET device_id = EXCLUDED.device_id, device_seq = EXCLUDED.device_seq, captured_at = EXCLUDED.captured_at,
               received_at = EXCLUDED.received_at, point = EXCLUDED.point, accuracy_m = EXCLUDED.accuracy_m, precision = EXCLUDED.precision, source = EXCLUDED.source,
               mocked = EXCLUDED.mocked, speed_mps = EXCLUDED.speed_mps, bearing_deg = EXCLUDED.bearing_deg,
               activity = COALESCE(EXCLUDED.activity, latest_locations.activity),
               activity_certainty = COALESCE(EXCLUDED.activity_certainty, latest_locations.activity_certainty),
               activity_at = COALESCE(EXCLUDED.activity_at, latest_locations.activity_at),
               battery_percent = CASE WHEN EXCLUDED.battery_at IS NULL THEN latest_locations.battery_percent ELSE EXCLUDED.battery_percent END,
               battery_charging = CASE WHEN EXCLUDED.battery_at IS NULL THEN latest_locations.battery_charging ELSE EXCLUDED.battery_charging END,
               battery_at = COALESCE(EXCLUDED.battery_at, latest_locations.battery_at),
               updated_at = EXCLUDED.updated_at""",
            row.accountId, row.deviceId, row.deviceSeq, row.capturedAt, row.receivedAt, row.coordinate.longitude, row.coordinate.latitude,
            row.accuracyMeters, row.precision, row.source, row.mocked, row.speedMps, row.bearingDegrees,
            row.activity, row.activityCertainty, row.activityAt, row.batteryPercent, row.batteryCharging, row.batteryAt, row.receivedAt
        )
    }

    fun deleteLatest(tx: Tx, accountId: UUID): Int = tx.execute("DELETE FROM latest_locations WHERE account_id = ?", accountId)

    private fun ResultSet.toLatest() = LatestLocationRow(
        accountId = getObject("account_id", UUID::class.java),
        deviceId = getString("device_id"),
        deviceSeq = getLong("device_seq"),
        capturedAt = instant("captured_at"),
        receivedAt = instant("received_at"),
        coordinate = Coordinate(getDouble("lat"), getDouble("lon")),
        accuracyMeters = getObject("accuracy_m")?.let { (it as Number).toFloat() },
        precision = LocationPrecision.valueOf(getString("precision")),
        source = LocationSource.valueOf(getString("source")),
        mocked = getBoolean("mocked"),
        speedMps = getObject("speed_mps")?.let { (it as Number).toFloat() },
        bearingDegrees = getObject("bearing_deg")?.let { (it as Number).toFloat() },
        activity = getString("activity"),
        activityCertainty = getString("activity_certainty"),
        batteryPercent = getObject("battery_percent")?.let { (it as Number).toInt() },
        batteryCharging = getObject("battery_charging") as Boolean?,
        batteryAt = instantOrNull("battery_at"),
        activityAt = instantOrNull("activity_at")
    )

    // ---- publication cursor and history -------------------------------------------------------------------------------

    fun lastSeq(tx: Tx, accountId: UUID, deviceId: String, forUpdate: Boolean = false): Long? =
        tx.queryOne("SELECT last_seq FROM location_publications WHERE account_id = ? AND device_id = ?" + if (forUpdate) " FOR UPDATE" else "", accountId, deviceId) { it.getLong(1) }

    fun setLastSeq(tx: Tx, accountId: UUID, deviceId: String, seq: Long, now: Instant) {
        tx.execute(
            "INSERT INTO location_publications (account_id, device_id, last_seq, updated_at) VALUES (?, ?, ?, ?) ON CONFLICT (account_id, device_id) DO UPDATE SET last_seq = EXCLUDED.last_seq, updated_at = EXCLUDED.updated_at",
            accountId, deviceId, seq, now
        )
    }

    /** Appends a trail point; the unique (account, device, seq) makes a retried batch a no-op. */
    fun appendHistory(tx: Tx, row: LatestLocationRow) {
        tx.execute(
            """INSERT INTO location_history (account_id, device_id, device_seq, captured_at, received_at, point, accuracy_m, precision, source, mocked)
               VALUES (?, ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?, ?, ?, ?) ON CONFLICT (account_id, device_id, device_seq) DO NOTHING""",
            row.accountId, row.deviceId, row.deviceSeq, row.capturedAt, row.receivedAt, row.coordinate.longitude, row.coordinate.latitude,
            row.accuracyMeters, row.precision, row.source, row.mocked
        )
    }

    /** [accountId]'s trail captured at or after [since], oldest first (2026-11-29). */
    fun historySince(tx: Tx, accountId: UUID, since: Instant): List<HistoryRow> =
        tx.query(
            "SELECT captured_at, ST_Y(point::geometry) AS lat, ST_X(point::geometry) AS lon, accuracy_m, precision FROM location_history WHERE account_id = ? AND captured_at >= ? ORDER BY captured_at",
            accountId, since
        ) { HistoryRow(it.instant("captured_at"), Coordinate(it.getDouble("lat"), it.getDouble("lon")), it.getObject("accuracy_m")?.let { a -> (a as Number).toFloat() }, LocationPrecision.valueOf(it.getString("precision"))) }

    /** The capture time of the newest trail point, to space the trail (server-side downsampling). */
    fun lastHistoryCapturedAt(tx: Tx, accountId: UUID): Instant? =
        tx.queryOne("SELECT captured_at FROM location_history WHERE account_id = ? ORDER BY captured_at DESC LIMIT 1", accountId) { it.instant("captured_at") }

    fun historyCount(tx: Tx, accountId: UUID): Long = tx.queryOne("SELECT count(*) FROM location_history WHERE account_id = ?", accountId) { it.getLong(1) } ?: 0L

    /** Retention: everything older than [before] goes; returns how many rows went. */
    fun deleteHistoryBefore(tx: Tx, before: Instant): Int = tx.execute("DELETE FROM location_history WHERE captured_at < ?", before)

    fun deleteHistory(tx: Tx, accountId: UUID): Int = tx.execute("DELETE FROM location_history WHERE account_id = ?", accountId)

    // ---- audit ------------------------------------------------------------------------------------------------------

    fun audit(tx: Tx, actor: UUID?, subject: UUID, circleId: UUID?, action: LocationAuditAction, at: Instant, deviceId: String? = null) {
        tx.execute("INSERT INTO location_audit (id, actor, subject, circle_id, action, at, device_id) VALUES (?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), actor, subject, circleId, action, at, deviceId)
    }
}
