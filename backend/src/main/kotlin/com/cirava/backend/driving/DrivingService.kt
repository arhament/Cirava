package com.cirava.backend.driving

import com.cirava.backend.persistence.Db
import com.cirava.contract.v1.DrivingInsightsDto
import com.cirava.contract.v1.DrivingLimits
import com.cirava.contract.v1.DrivingReasons
import com.cirava.contract.v1.DrivingSummaryDto
import com.cirava.app.domain.activity.ActivityCertainty
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Driving summaries on the server (docs/adr/0046).
 *
 * ## Why every read here is the subject's own
 *
 * The plan proposed gating cross-member summary reads on `Action.ViewDriving`, which exists and is
 * consent-gated on a `DrivingShareGrant`. The audit of this checkpoint found that grant has **no
 * server table at all** — it is device-local from Phase 9, which is why
 * `CircleAuthorityParityTest` skips every `ViewDriving` case by shape. So a cross-member read could
 * never be authorized: it would either be permanently denied, or authorized by something other than
 * the person's consent.
 *
 * Rather than invent a `driving_grants` table and the consent UI it would need, this checkpoint keeps
 * summaries **self-scoped**: the actor is the subject, so there is no evaluator call because there is
 * no question. Sharing driving history is a consent decision nobody has designed, and it is deferred
 * with that reason recorded rather than approximated.
 */
class DrivingService(private val db: Db, private val clock: Clock) {

    sealed interface Failure {
        data class Invalid(val reason: String) : Failure
    }

    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Refused(val failure: Failure) : Outcome<Nothing>
    }

    /** What an upload did: how many were new, and how many were already here. */
    data class Accepted(val stored: Int, val duplicates: Int)

    /**
     * Stores the drives a phone has finished. Idempotent by the device's own id, so a queue drained
     * twice after a tunnel cannot double-count a journey.
     */
    suspend fun publish(accountId: UUID, summaries: List<DrivingSummaryDto>): Outcome<Accepted> {
        if (summaries.size > DrivingLimits.MAX_SUMMARIES_PER_UPLOAD) {
            return Outcome.Refused(Failure.Invalid(DrivingReasons.TOO_MANY))
        }
        val now = clock.instant()
        val rows = summaries.map { dto -> validate(accountId, dto, now) ?: return Outcome.Refused(Failure.Invalid(DrivingReasons.MALFORMED)) }
        return db.transaction { tx ->
            var stored = 0
            rows.forEach { if (DrivingStore.insert(tx, it)) stored++ }
            Outcome.Ok(Accepted(stored, rows.size - stored))
        }
    }

    suspend fun history(accountId: UUID, limit: Int?): List<DrivingSummaryDto> {
        // Clamped rather than refused: a client asking for too much is answered with what is
        // reasonable, the same way messaging history treats an oversized page.
        val bounded = (limit ?: DrivingLimits.DEFAULT_HISTORY).coerceIn(1, DrivingLimits.MAX_HISTORY)
        return db.read { tx -> DrivingStore.history(tx, accountId, bounded).map { it.toDto() } }
    }

    /**
     * Descriptive totals over a window.
     *
     * Descriptive is the constraint (docs/adr/0046): counts and sums of things that happened. No
     * score, no rating, no risk number, and nothing inferred about health, mood or dangerousness — a
     * "driving score" is a judgement a family-safety product has no business making from a speed
     * trace it deliberately does not keep.
     */
    suspend fun insights(accountId: UUID, days: Long): DrivingInsightsDto {
        val to = clock.instant()
        val from = to.minus(Duration.ofDays(days.coerceIn(1, DrivingLimits.RETENTION_DAYS)))
        val totals = db.read { tx -> DrivingStore.totals(tx, accountId, from, to) }
        return DrivingInsightsDto(
            driveCount = totals.driveCount,
            totalSeconds = totals.totalSeconds,
            totalMeters = totals.totalMeters,
            longestDriveMeters = totals.longestDriveMeters,
            longestDriveSeconds = totals.longestDriveSeconds,
            from = from,
            to = to
        )
    }

    /** Retention, on the five-minute maintenance pass. Returns how many summaries went. */
    suspend fun runUpkeep(retention: Duration): Int = db.transaction { tx ->
        DrivingStore.deleteEndedBefore(tx, clock.instant().minus(retention))
    }

    /**
     * A summary is rejected rather than corrected. A phone that reports a drive ending before it
     * started, or a certainty outside the vocabulary, has a bug, and storing a repaired version of
     * its claim would hide that from everybody including whoever has to fix it.
     */
    private fun validate(accountId: UUID, dto: DrivingSummaryDto, now: Instant): DrivingSummaryRow? {
        val id = runCatching { UUID.fromString(dto.summaryId) }.getOrNull() ?: return null
        val certainty = runCatching { ActivityCertainty.valueOf(dto.certainty) }.getOrNull() ?: return null
        if (dto.endedAt.isBefore(dto.startedAt)) return null
        if (dto.durationSeconds < 0) return null
        val distance = dto.distanceMeters
        if (distance != null && distance < 0) return null
        // A drive cannot have been observed for longer than it lasted, and cannot end in the future:
        // both would be a clock the server has no reason to believe.
        if (dto.durationSeconds > Duration.between(dto.startedAt, dto.endedAt).seconds + CLOCK_SLACK_SECONDS) return null
        if (dto.endedAt.isAfter(now.plusSeconds(CLOCK_SLACK_SECONDS))) return null
        val tripId = dto.tripId?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: return null }
        return DrivingSummaryRow(
            id = id,
            accountId = accountId,
            startedAt = dto.startedAt,
            endedAt = dto.endedAt,
            durationSeconds = dto.durationSeconds,
            distanceMeters = distance,
            certainty = certainty.name,
            tripId = tripId,
            createdAt = now
        )
    }

    private fun DrivingSummaryRow.toDto() = DrivingSummaryDto(
        summaryId = id.toString(),
        accountId = accountId.toString(),
        startedAt = startedAt,
        endedAt = endedAt,
        durationSeconds = durationSeconds,
        distanceMeters = distanceMeters,
        certainty = certainty,
        tripId = tripId?.toString()
    )

    private companion object {
        /** A phone's clock and the server's disagree by seconds, routinely. Minutes would be a fault. */
        const val CLOCK_SLACK_SECONDS = 120L
    }
}
