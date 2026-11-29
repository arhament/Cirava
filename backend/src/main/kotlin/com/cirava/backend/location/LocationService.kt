package com.cirava.backend.location

import com.cirava.app.domain.circle.CircleError
import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.circle.CircleLifecyclePolicy
import com.cirava.app.domain.circle.CircleOutcome
import com.cirava.app.domain.circle.MembershipState
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.location.FreshnessPolicy
import com.cirava.app.domain.location.LocationPrecision
import com.cirava.app.domain.location.LocationSource
import com.cirava.app.domain.location.cloud.LocationPublicationRules
import com.cirava.app.domain.location.share.GrantId
import com.cirava.app.domain.location.share.GrantPolicy
import com.cirava.app.domain.location.share.GrantState
import com.cirava.app.domain.location.share.LocationShareGrant
import com.cirava.app.domain.location.share.LocationShareScope
import com.cirava.app.domain.permission.Action
import com.cirava.app.domain.permission.Decision
import com.cirava.app.domain.permission.DenialReason
import com.cirava.app.domain.permission.PermissionEvaluator
import com.cirava.app.domain.permission.Resource
import com.cirava.backend.circles.CircleAuthority
import com.cirava.backend.circles.CircleStore
import com.cirava.backend.events.OutboxWriter
import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import com.cirava.contract.v1.LocationPointDto
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.toKotlinDuration

/**
 * The location cloud's authority (docs/adr/0038). Every read of another person's
 * point goes through the shared evaluator over rows in the same transaction; every
 * publish is validated against the server's clock and accepted only if newer than
 * what the server already holds; every consent change writes its audit line and its
 * outbox event in the same commit. Nothing here logs a coordinate.
 */
class LocationService(
    private val db: Db,
    private val outbox: OutboxWriter,
    private val clock: Clock,
    private val history: HistoryPolicy = HistoryPolicy(),
    private val freshness: FreshnessPolicy = FreshnessPolicy.InitialDefaults
) {
    /** How much trail the server keeps (docs/adr/0038 §28). Free-tier defaults; configurable. */
    data class HistoryPolicy(
        val retention: Duration = Duration.ofDays(1),
        /** A trail point is kept only when this much time has passed since the previous one. */
        val minSpacing: Duration = Duration.ofMinutes(5),
        val maxPointsPerAccount: Long = 400
    )

    val historyPolicy: HistoryPolicy get() = history

    // ---- consent --------------------------------------------------------------------------------------------------

    suspend fun grant(actor: UUID, circleId: UUID, recipient: UUID, validFor: Duration?): CircleOutcome<LocationShareGrant> = db.transaction { tx ->
        val now = clock.instant()
        if (actor == recipient) return@transaction CircleOutcome.Err(CircleError.InvalidInput("You can't share your location with yourself."))
        if (validFor != null && (validFor < MIN_VALIDITY || validFor > MAX_VALIDITY)) return@transaction CircleOutcome.Err(CircleError.InvalidInput("Sharing must last between a minute and thirty days."))
        val circle = CircleStore.getCircle(tx, circleId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.CircleNotFound)
        if (!CircleLifecyclePolicy.isActive(circle, now)) return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.CircleNotActive))
        val mine = CircleStore.getMembership(tx, circleId, actor) ?: return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.NotAMember))
        if (mine.state != MembershipState.Active) return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.MembershipNotActive))
        val theirs = CircleStore.getMembership(tx, circleId, recipient) ?: return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.TargetNotFound))
        if (theirs.state != MembershipState.Active) return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.TargetNotActiveMember))
        // Not to somebody this person blocked (policy B9/#10, 2026-11-29): unblock first, then share by choice.
        if (com.cirava.backend.trust.BlockStore.blocks(tx, actor, recipient)) return@transaction CircleOutcome.Err(CircleError.InvalidInput("Unblock this person before sharing your location with them."))
        LocationStore.findLiveGrant(tx, circleId, actor, recipient)?.let { existing ->
            if (GrantPolicy.isEffective(existing, now)) return@transaction CircleOutcome.Ok(existing)
            LocationStore.updateGrantState(tx, UUID.fromString(existing.id.value), GrantState.Expired, null)
        }
        val grant = LocationShareGrant(
            id = GrantId(UUID.randomUUID().toString()), granter = AccountId(actor.toString()), recipient = AccountId(recipient.toString()),
            circleId = CircleId(circleId.toString()), scope = LocationShareScope.Continuous, createdAt = now, expiresAt = validFor?.let { now.plus(it) }, state = GrantState.Granted
        )
        LocationStore.insertGrant(tx, grant)
        LocationStore.audit(tx, actor, actor, circleId, LocationAuditAction.ShareGranted, now)
        CircleStore.appendEvent(tx, circleId, "LocationShareGranted", actor, now, member = recipient)
        outbox.append(tx, "Circle", circleId.toString(), "LocationShareGranted", """{"circleId":"$circleId","member":"$actor","recipient":"$recipient","grantId":"${grant.id.value}"}""")
        CircleOutcome.Ok(grant)
    }

    suspend fun revoke(actor: UUID, grantId: UUID): CircleOutcome<LocationShareGrant> = db.transaction { tx ->
        val now = clock.instant()
        val grant = LocationStore.getGrant(tx, grantId, forUpdate = true) ?: return@transaction CircleOutcome.Err(CircleError.GrantNotFound)
        // Consent belongs to the person who gave it. No role, including owner, revokes it for them.
        if (grant.granter.value != actor.toString()) return@transaction CircleOutcome.Err(CircleError.Denied(DenialReason.NotTheGranter))
        if (grant.state == GrantState.Revoked) return@transaction CircleOutcome.Ok(grant)
        LocationStore.updateGrantState(tx, grantId, GrantState.Revoked, now)
        val circleId = UUID.fromString(grant.circleId.value)
        val recipient = UUID.fromString(grant.recipient.value)
        LocationStore.audit(tx, actor, actor, circleId, LocationAuditAction.ShareRevoked, now)
        CircleStore.appendEvent(tx, circleId, "LocationShareRevoked", actor, now, member = recipient)
        outbox.append(tx, "Circle", circleId.toString(), "LocationShareRevoked", """{"circleId":"$circleId","member":"$actor","recipient":"$recipient","grantId":"$grantId"}""")
        CircleOutcome.Ok(grant.copy(state = GrantState.Revoked, revokedAt = now))
    }

    /**
     * Ends every live grant from [actor] to [recipient], in [tx] (a block, policy B9, 2026-11-29): the same steps as
     * [revoke] for each, audited and announced. Returns (circle, recipient) of each grant ended.
     */
    fun revokeAllTo(tx: Tx, actor: UUID, recipient: UUID, now: java.time.Instant): List<Pair<UUID, UUID>> {
        val live = tx.query(
            "SELECT id, circle_id FROM location_grants WHERE granter = ? AND recipient = ? AND state = 'Granted' FOR UPDATE",
            actor, recipient
        ) { it.getObject("id", UUID::class.java) to it.getObject("circle_id", UUID::class.java) }
        return live.map { (grantId, circleId) ->
            LocationStore.updateGrantState(tx, grantId, GrantState.Revoked, now)
            LocationStore.audit(tx, actor, actor, circleId, LocationAuditAction.ShareRevoked, now)
            CircleStore.appendEvent(tx, circleId, "LocationShareRevoked", actor, now, member = recipient)
            outbox.append(tx, "Circle", circleId.toString(), "LocationShareRevoked", """{"circleId":"$circleId","member":"$actor","recipient":"$recipient","grantId":"$grantId"}""")
            circleId to recipient
        }
    }

    /** Maintenance: grants past their end become Expired rows and their recipients are told. */
    suspend fun expireDue(): Int = db.transaction { tx ->
        val now = clock.instant()
        val due = LocationStore.expireDue(tx, now)
        due.forEach { g ->
            val circleId = UUID.fromString(g.circleId.value)
            LocationStore.audit(tx, null, UUID.fromString(g.granter.value), circleId, LocationAuditAction.ShareExpired, now)
            outbox.append(tx, "Circle", circleId.toString(), "LocationShareExpired", """{"circleId":"$circleId","member":"${g.granter.value}","recipient":"${g.recipient.value}","grantId":"${g.id.value}"}""")
        }
        due.size
    }

    // ---- publishing ---------------------------------------------------------------------------------------------------

    /** [visibleTo]: per circle, the recipients entitled to hear about the new point right now. */
    data class PublishResult(val accepted: List<Long>, val rejected: List<Pair<Long, String>>, val latestCapturedAt: Instant?, val visibleTo: Map<UUID, Set<UUID>>)

    /**
     * A batch from one device. Each point is validated on its own; the newest acceptable
     * point replaces the latest row only if its capture is newer (the monotonic rule); the
     * trail takes points spaced by policy. A sequence at or below the device's cursor is a
     * retry and is acknowledged as accepted without being applied again.
     */
    suspend fun publish(actor: UUID, deviceId: String, points: List<LocationPointDto>): PublishResult = db.transaction { tx ->
        val now = clock.instant()
        val accepted = ArrayList<Long>()
        val rejected = ArrayList<Pair<Long, String>>()
        val cursor = LocationStore.lastSeq(tx, actor, deviceId, forUpdate = true) ?: -1L
        var highest = cursor
        var current = LocationStore.latest(tx, actor, forUpdate = true)
        val wasPublishing = current != null
        var lastTrail = LocationStore.lastHistoryCapturedAt(tx, actor)
        var trailCount = LocationStore.historyCount(tx, actor)
        for (p in points.sortedBy { it.deviceSeq }) {
            if (p.deviceSeq <= cursor) { accepted += p.deviceSeq; continue } // a retry of something already taken
            val row = validate(actor, deviceId, p, now)
            if (row == null) { rejected += p.deviceSeq to reason(p, now); continue }
            accepted += p.deviceSeq
            highest = maxOf(highest, p.deviceSeq)
            if (current == null || row.capturedAt.isAfter(current.capturedAt)) {
                LocationStore.upsertLatest(tx, row); current = row
            }
            if (lastTrail == null || Duration.between(lastTrail, row.capturedAt) >= history.minSpacing) {
                if (trailCount < history.maxPointsPerAccount) { LocationStore.appendHistory(tx, row); lastTrail = row.capturedAt; trailCount++ }
            }
        }
        if (highest > cursor) LocationStore.setLastSeq(tx, actor, deviceId, highest, now)
        if (!wasPublishing && current != null) LocationStore.audit(tx, actor, actor, null, LocationAuditAction.PublishingStarted, now, deviceId)
        // Who is entitled to hear about this point right now: every live grant's recipient whose standing still holds.
        val visibleTo = if (current != null && accepted.isNotEmpty()) viewersOf(tx, actor, now) else emptyMap()
        PublishResult(accepted, rejected, current?.capturedAt, visibleTo)
    }

    private fun validate(actor: UUID, deviceId: String, p: LocationPointDto, now: Instant): LatestLocationRow? {
        val coordinate = runCatching { Coordinate(p.latitude, p.longitude) }.getOrNull() ?: return null
        if (LocationPublicationRules.validate(p.capturedAt, p.accuracyMeters, p.speedMps, p.bearingDegrees, now) != null) return null
        val precision = runCatching { LocationPrecision.valueOf(p.precision) }.getOrNull() ?: return null
        val source = runCatching { LocationSource.valueOf(p.source) }.getOrNull()?.takeIf { it != LocationSource.GeofenceTransition && it != LocationSource.ManualCheckIn } ?: return null
        // The activity the device derived, validated against the closed vocabulary rather than trusted
        // (docs/adr/0046). A client sending something the enum does not contain gets no activity at
        // all, not a rejected point: the position is still worth keeping, and an unrecognised activity
        // is exactly as informative as none. The pair is taken only when both halves are present and
        // legal, because a kind with no certainty would be read as a confident one.
        val activity = runCatching { p.activity?.let { com.cirava.app.domain.activity.ActivityKind.valueOf(it) } }.getOrNull()
        val certainty = runCatching { p.activityCertainty?.let { com.cirava.app.domain.activity.ActivityCertainty.valueOf(it) } }.getOrNull()
        // The one claim the model forbids, refused here too: a server that accepted it would have a
        // row V014's CHECK then rejects, failing the whole batch for one bad field.
        val honest = activity != null && certainty != null &&
            !(activity == com.cirava.app.domain.activity.ActivityKind.Cycling && certainty == com.cirava.app.domain.activity.ActivityCertainty.High)
        return LatestLocationRow(
            actor, deviceId, p.deviceSeq, p.capturedAt, now, coordinate, p.accuracyMeters, precision, source, p.mocked, p.speedMps, p.bearingDegrees,
            activity = if (honest) activity!!.name else null,
            activityCertainty = if (honest) certainty!!.name else null,
            // Dated from the sample it was derived from, not from arrival: a reader must be able to
            // tell a current activity from one kept through an upload that could not classify.
            activityAt = if (honest) p.capturedAt else null,
            // Battery (V026): a percentage outside 0–100 is dropped, not the point, as with an unknown activity.
            batteryPercent = p.batteryPercent?.takeIf { it in 0..100 },
            batteryCharging = p.batteryPercent?.takeIf { it in 0..100 }?.let { p.charging },
            batteryAt = p.batteryPercent?.takeIf { it in 0..100 }?.let { p.capturedAt }
        )
    }

    private fun reason(p: LocationPointDto, now: Instant): String {
        if (runCatching { Coordinate(p.latitude, p.longitude) }.isFailure) return LocationPublicationRules.Rejection.CoordinateOutOfRange.name
        LocationPublicationRules.validate(p.capturedAt, p.accuracyMeters, p.speedMps, p.bearingDegrees, now)?.let { return it.name }
        return "Malformed"
    }

    /** Stop publishing: the latest point goes, so no viewer is shown a position the person withdrew. */
    suspend fun stopPublishing(actor: UUID, deviceId: String): Map<UUID, Set<UUID>> = db.transaction { tx ->
        val now = clock.instant()
        val had = LocationStore.deleteLatest(tx, actor) > 0
        if (had) LocationStore.audit(tx, actor, actor, null, LocationAuditAction.PublishingStopped, now, deviceId)
        if (had) viewersOf(tx, actor, now) else emptyMap()
    }

    /** Per circle, everyone with a live grant from [subject] who is still an active member of that active circle. */
    fun viewersOf(tx: Tx, subject: UUID, now: Instant): Map<UUID, Set<UUID>> =
        LocationStore.liveGrantsBy(tx, subject).filter { g ->
            val circleId = UUID.fromString(g.circleId.value)
            val recipient = UUID.fromString(g.recipient.value)
            val ctx = CircleAuthority.context(tx, circleId, recipient, subject, now) ?: return@filter false
            PermissionEvaluator.evaluate(AccountId(recipient.toString()), Action.ViewLocation, Resource.MemberResource(g.circleId, AccountId(subject.toString())), ctx) is Decision.Allowed
        }.groupBy({ UUID.fromString(it.circleId.value) }, { UUID.fromString(it.recipient.value) }).mapValues { it.value.toSet() }

    // ---- reading -------------------------------------------------------------------------------------------------------

    data class VisibleMember(val row: LatestLocationRow, val freshness: String)
    data class Unavailable(val accountId: UUID, val reason: String)
    data class CircleSnapshot(val visible: List<VisibleMember>, val unavailable: List<Unavailable>, val version: String, val serverTime: Instant)

    data class MemberHistory(val since: Instant, val points: List<HistoryRow>, val serverTime: Instant)

    /**
     * [member]'s recent trail, for [actor] (2026-11-29). The same decision as the circle snapshot: the evaluator over
     * the rows, with the grant from [member] to [actor] in [circleId]; anything else is "not found", so a refusal says
     * nothing about whether a trail exists. Only points captured since that grant began, within the retention: what
     * somebody did before they chose to share is not shown. Each read is audited, without a coordinate.
     */
    suspend fun memberHistory(actor: UUID, circleId: UUID, member: UUID): CircleOutcome<MemberHistory> = db.transaction { tx ->
        val now = clock.instant()
        val notFound = CircleOutcome.Err(CircleError.MembershipNotFound)
        if (actor == member) return@transaction notFound
        val gate = CircleAuthority.authorize(tx, actor, Action.ViewMembers, Resource.CircleResource(CircleId(circleId.toString())), now)
        if (gate is CircleOutcome.Err) return@transaction gate
        val grant = LocationStore.liveGrantsIn(tx, circleId).firstOrNull { it.granter.value == member.toString() && it.recipient.value == actor.toString() }
            ?: return@transaction notFound
        val ctx = CircleAuthority.context(tx, circleId, actor, member, now)?.copy(locationGrant = grant) ?: return@transaction notFound
        when (PermissionEvaluator.evaluate(AccountId(actor.toString()), Action.ViewLocation, Resource.MemberResource(CircleId(circleId.toString()), AccountId(member.toString())), ctx)) {
            is Decision.Denied -> return@transaction notFound
            is Decision.Allowed -> Unit
        }
        val since = maxOf(grant.createdAt, now.minus(history.retention))
        val points = LocationStore.historySince(tx, member, since)
        LocationStore.audit(tx, actor, member, circleId, LocationAuditAction.HistoryViewed, now)
        CircleOutcome.Ok(MemberHistory(since, points, now))
    }

    /**
     * The members of [circleId] the [actor] may see right now, each decided by the evaluator
     * over the rows, with their latest point. A member the actor may not see appears in
     * `unavailable` with the one reason the actor is entitled to. The actor's own point is
     * included when it exists (they may always see themselves).
     */
    suspend fun circleSnapshot(actor: UUID, circleId: UUID): CircleOutcome<CircleSnapshot> = db.read { tx ->
        val now = clock.instant()
        val gate = CircleAuthority.authorize(tx, actor, Action.ViewMembers, Resource.CircleResource(CircleId(circleId.toString())), now)
        if (gate is CircleOutcome.Err) return@read CircleOutcome.Err(gate.error)
        val members = CircleStore.memberships(tx, circleId).filter { it.state == MembershipState.Active }
        val grants = LocationStore.liveGrantsIn(tx, circleId).associateBy { it.granter.value to it.recipient.value }
        val allowed = ArrayList<UUID>()
        val unavailable = ArrayList<Unavailable>()
        for (m in members) {
            val member = UUID.fromString(m.accountId.value)
            if (member == actor) { allowed += member; continue }
            val ctx = CircleAuthority.context(tx, circleId, actor, member, now)!!.copy(locationGrant = grants[m.accountId.value to actor.toString()])
            when (PermissionEvaluator.evaluate(AccountId(actor.toString()), Action.ViewLocation, Resource.MemberResource(CircleId(circleId.toString()), m.accountId), ctx)) {
                is Decision.Allowed -> allowed += member
                is Decision.Denied -> unavailable += Unavailable(member, "NotShared")
            }
        }
        val latest = LocationStore.latestFor(tx, allowed)
        val visible = allowed.mapNotNull { id -> latest[id]?.let { VisibleMember(it, freshness.classify(java.time.Duration.between(it.capturedAt, now).toKotlinDuration().coerceAtLeast(kotlin.time.Duration.ZERO)).toString()) } }
        allowed.filter { it !in latest }.forEach { if (it != actor) unavailable += Unavailable(it, "NeverPublished") }
        val version = com.cirava.backend.infrastructure.sha256Hex(
            visible.joinToString("|") { it.row.accountId.toString() + ":" + it.row.capturedAt.toEpochMilli() + ":" + it.row.deviceSeq } + "#" + unavailable.joinToString("|") { it.accountId.toString() + ":" + it.reason }
        ).take(32)
        CircleOutcome.Ok(CircleSnapshot(visible, unavailable.sortedBy { it.accountId }, version, now))
    }

    /** May [actor] see [subject]'s location in [circleId] right now? The realtime hub asks this per event. */
    suspend fun maySee(actor: UUID, subject: UUID, circleId: UUID): Boolean = db.read { tx ->
        val now = clock.instant()
        val ctx = CircleAuthority.context(tx, circleId, actor, subject, now) ?: return@read false
        PermissionEvaluator.evaluate(AccountId(actor.toString()), Action.ViewLocation, Resource.MemberResource(CircleId(circleId.toString()), AccountId(subject.toString())), ctx) is Decision.Allowed
    }

    data class Visibility(val given: List<LocationShareGrant>, val received: List<LocationShareGrant>, val latest: LatestLocationRow?, val serverTime: Instant)

    suspend fun visibility(actor: UUID): Visibility = db.read { tx ->
        val now = clock.instant()
        Visibility(
            given = LocationStore.liveGrantsBy(tx, actor).filter { GrantPolicy.isEffective(it, now) },
            received = LocationStore.liveGrantsTo(tx, actor).filter { GrantPolicy.isEffective(it, now) },
            latest = LocationStore.latest(tx, actor),
            serverTime = now
        )
    }

    // ---- retention and deletion ----------------------------------------------------------------------------------------

    /** Maintenance: the trail never outlives the policy. */
    suspend fun applyRetention(): Int = db.transaction { tx -> LocationStore.deleteHistoryBefore(tx, clock.instant().minus(history.retention)) }

    /** The person's own request: their trail and their latest point go now. */
    suspend fun deleteMyLocationData(actor: UUID): Unit = db.transaction { tx ->
        val now = clock.instant()
        LocationStore.deleteHistory(tx, actor)
        LocationStore.deleteLatest(tx, actor)
        LocationStore.audit(tx, actor, actor, null, LocationAuditAction.HistoryDeleted, now)
    }

    companion object {
        val MIN_VALIDITY: Duration = Duration.ofMinutes(1)
        val MAX_VALIDITY: Duration = Duration.ofDays(30)
    }
}
