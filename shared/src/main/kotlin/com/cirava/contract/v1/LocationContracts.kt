package com.cirava.contract.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

/*
 * Location cloud (docs/adr/0038, 0039). A published point carries what a viewer needs
 * to be told the truth and nothing about the device; the server adds its own clock and
 * decides, per member, whether the caller may see anything at all. No route hands out
 * a location by account id: visibility is always derived inside a circle.
 */

/** One fix as the phone offers it. `deviceSeq` increases per device and lets a retry be recognised. */
@Serializable
data class LocationPointDto(
    val deviceSeq: Long,
    val latitude: Double,
    val longitude: Double,
    @Serializable(InstantIso::class) val capturedAt: Instant,
    val accuracyMeters: Float?,
    /** "Gnss", "Network", "Passive", "Unknown". */
    val source: String,
    /** "Precise" or "Approximate": what the sharer allowed, never more than the OS granted. */
    val precision: String,
    val mocked: Boolean,
    val speedMps: Float? = null,
    val bearingDegrees: Float? = null,
    /**
     * What the **publishing device** concluded it was doing, from its own sample stream
     * (`ActivityKind`: Stationary, Walking, Cycling, Driving, Unknown). Absent from an older client,
     * and absent when the phone could not classify honestly — which is a real answer and must not be
     * read as Stationary (docs/adr/0046).
     *
     * Derived on the device rather than here on purpose: the device has the cadence, the accuracy and
     * the samples it discarded, and deriving a new inference server-side from a position would be a
     * new use of data the person consented to for a different question.
     */
    val activity: String? = null,
    /** `ActivityCertainty`: Low, Medium or High. Travels with [activity] or not at all. */
    val activityCertainty: String? = null,
    /**
     * The phone's battery, 0–100, and whether it is charging (2026-11-29). Optional: an older phone sends none.
     * Seen only by people who may see the position, under the same grant; kept with the latest point only, never in
     * the trail.
     */
    val batteryPercent: Int? = null,
    val charging: Boolean? = null
)

@Serializable
data class PublishLocationRequest(val points: List<LocationPointDto>)

@Serializable
data class RejectedPointDto(val deviceSeq: Long, val reason: String)

@Serializable
data class PublishLocationResponse(
    val accepted: List<Long>,
    val rejected: List<RejectedPointDto>,
    /** The capture time of the server's current latest point for this account, after this publish. */
    @Serializable(InstantIso::class) val latestCapturedAt: Instant?,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/** A member's location as the caller may see it. Present only when the evaluator allowed the view. */
@Serializable
data class MemberLocationDto(
    val accountId: String,
    val latitude: Double,
    val longitude: Double,
    @Serializable(InstantIso::class) val capturedAt: Instant,
    @Serializable(InstantIso::class) val serverReceivedAt: Instant,
    val accuracyMeters: Float?,
    val precision: String,
    val source: String,
    val mocked: Boolean,
    val speedMps: Float? = null,
    val bearingDegrees: Float? = null,
    val deviceSeq: Long,
    /** The server's classification at answer time, a hint only: the reader re-derives from capturedAt. */
    val freshness: String,
    /**
     * What this member's phone said it was doing, when it said anything (docs/adr/0046).
     *
     * Visible under the **same** grant as the position, and no other: an activity is strictly less
     * than a coordinate, so it needs no new consent and gets no new one. A member this caller may not
     * see does not appear here at all — they appear in the unavailable list, where "not shared" is a
     * fact about consent rather than an activity.
     */
    val activity: String? = null,
    val activityCertainty: String? = null,
    /** When the activity was observed. Older than [capturedAt] when the last upload could not classify. */
    @Serializable(InstantIso::class) val activityAt: Instant? = null,
    /** The member's battery as their phone last said, and when (2026-11-29). Same grant as the position. */
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    @Serializable(InstantIso::class) val batteryAt: Instant? = null
)

/** A member the caller may not see, and the one honest reason the caller is entitled to. */
@Serializable
data class MemberLocationUnavailableDto(
    val accountId: String,
    /** "NotShared" (no effective grant to the caller) or "NeverPublished" (a grant, but no point yet). */
    val reason: String
)

@Serializable
data class CircleLocationsResponse(
    val circleId: String,
    val visible: List<MemberLocationDto>,
    val unavailable: List<MemberLocationUnavailableDto>,
    /** Changes whenever any visible point or grant changes; a poll with a matching `If-None-Match` gets 304. */
    val version: String,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class LocationGrantDto(
    val grantId: String,
    val circleId: String,
    val granter: String,
    val recipient: String,
    val scope: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val expiresAt: Instant?,
    val state: String,
    @Serializable(InstantIso::class) val revokedAt: Instant?
)

/** Share my location with one member of this circle, for a bounded or open-ended time. */
@Serializable
data class CreateLocationGrantRequest(
    val recipientAccountId: String,
    /** Between 60 and 2 592 000 (30 days); absent means until revoked. */
    val validForSeconds: Long? = null
)

/** What the server knows about me: who I share with, who shares with me, and my own latest point as it holds it. */
@Serializable
data class LocationVisibilityResponse(
    val given: List<LocationGrantDto>,
    val received: List<LocationGrantDto>,
    val latest: MemberLocationDto?,
    @Serializable(InstantIso::class) val serverTime: Instant
)

/** Realtime mode the server runs in; the phone reads it from `/v1/meta` (docs/adr/0039). */
object RealtimeModes {
    const val WEBSOCKET = "websocket"
    const val POLL = "poll"
}

/*
 * Realtime frames over `/v1/realtime` (docs/adr/0039): one JSON object per text frame,
 * discriminated by "type". The access token travels in the first frame, never in the URL.
 */
@Serializable
sealed class RealtimeClientFrame {
    @Serializable @SerialName("auth") data class Auth(val accessToken: String) : RealtimeClientFrame()
    @Serializable @SerialName("subscribe") data class Subscribe(val circleId: String) : RealtimeClientFrame()
    @Serializable @SerialName("unsubscribe") data class Unsubscribe(val circleId: String) : RealtimeClientFrame()
    @Serializable @SerialName("ping") data object Ping : RealtimeClientFrame()
}

@Serializable
sealed class RealtimeServerFrame {
    @Serializable @SerialName("ready") data class Ready(val connectionId: String, @Serializable(InstantIso::class) val serverTime: Instant) : RealtimeServerFrame()
    @Serializable @SerialName("subscribed") data class Subscribed(val circleId: String, val version: String) : RealtimeServerFrame()
    @Serializable @SerialName("denied") data class Denied(val circleId: String, val reason: String) : RealtimeServerFrame()
    @Serializable @SerialName("location") data class Location(val circleId: String, val member: MemberLocationDto) : RealtimeServerFrame()
    /** A member's visibility to this viewer changed: "Granted" (fetch the snapshot) or "Ended" (drop the marker now). */
    @Serializable @SerialName("visibility") data class Visibility(val circleId: String, val subject: String, val state: String) : RealtimeServerFrame()
    /** A trip this viewer may see started or moved on: the whole shared view, so no follow-up fetch is needed (docs/adr/0043). */
    @Serializable @SerialName("trip") data class Trip(val circleId: String, val trip: SharedTripDto) : RealtimeServerFrame()

    /**
     * A trip stopped being visible here, and why: "Ended" (the traveller arrived or stopped),
     * "Revoked" (they withdrew this circle's share) or "Expired". The viewer drops it now
     * rather than waiting for a fetch to stop returning it.
     */
    @Serializable @SerialName("tripEnded") data class TripEnded(val circleId: String, val tripId: String, val reason: String) : RealtimeServerFrame()

    /**
     * Something in the circle's planner changed (docs/adr/0044). The frame names *what* changed and
     * carries its id, not its content: a viewer fetches the object through the authorized read, so a
     * frame can never become a way around a permission. [kind] is one of [PlannerChangeKinds].
     */
    @Serializable @SerialName("planner") data class Planner(
        val circleId: String,
        val kind: String,
        val id: String
    ) : RealtimeServerFrame()

    /**
     * Something in a conversation changed (docs/adr/0045). Keyed by **conversation**, not by circle,
     * because a direct conversation has no circle — and deliberately carrying no body.
     *
     * [sequence] is the position the server assigned, so a device can tell at a glance whether this
     * is news or something it already has, and [id] names the object. The words themselves are
     * fetched through the authorized read, which is what keeps a frame from ever becoming a way past
     * a permission. [kind] is one of [MessagingChangeKinds].
     */
    @Serializable @SerialName("messaging") data class Messaging(
        val conversationId: String,
        val kind: String,
        val sequence: Long,
        val id: String
    ) : RealtimeServerFrame()

    /**
     * Something happened to a call this account is in (docs/adr/0050): [event] is one of [CallEvents].
     * Carries no description and no state: the phone reads the call through the authorized route.
     */
    @Serializable @SerialName("call") data class Call(val callId: String, val event: String) : RealtimeServerFrame()

    /**
     * What a push would have said (docs/adr/0036), for a phone whose connection is open now: the same three
     * identifiers, for the targets in [PushKeys.LIVE_TARGETS]. Until 2026-11-24 an open app learned that
     * somebody asked for help only when a push arrived; where push cannot arrive, not until it was reopened.
     * The phone then reads the fact through the authorized route. A phone that predates this frame ignores it.
     */
    @Serializable @SerialName("wakeUp") data class WakeUp(val eventId: String, val targetType: String, val targetId: String) : RealtimeServerFrame()

    @Serializable @SerialName("pong") data object Pong : RealtimeServerFrame()
    /** The server is closing this connection and says why: "Unauthorized", "SessionEnded", "TooManyConnections", "Replaced". */
    @Serializable @SerialName("closing") data class Closing(val reason: String) : RealtimeServerFrame()
}

object RealtimeLimits {
    const val MAX_SUBSCRIPTIONS_PER_CONNECTION = 20
    const val MAX_CONNECTIONS_PER_DEVICE = 1
    const val MAX_FRAME_BYTES = 8 * 1024
}

// ---- driving summaries (Phase 17, docs/adr/0046) -----------------------------------------------

/**
 * What a drive was, never where it went.
 *
 * No coordinate, no polyline, no speed trace — the same line ADR 0025 drew for the device-local
 * record and V012 held for safety. [distanceMeters] is null when the phone could not measure it
 * honestly, because a zero would read as "went nowhere".
 */
@Serializable
data class DrivingSummaryDto(
    /** The device's own id for the drive, so a retried upload is the same summary rather than a second one. */
    val summaryId: String,
    val accountId: String,
    @Serializable(InstantIso::class) val startedAt: Instant,
    @Serializable(InstantIso::class) val endedAt: Instant,
    /** Observed driving time, which is not `endedAt - startedAt`: the phone knows what it slept through. */
    val durationSeconds: Long,
    val distanceMeters: Int? = null,
    /** `ActivityCertainty`. A drive the phone was never sure about says so rather than being dropped. */
    val certainty: String,
    /** The trip this drive belonged to, when the driver declared one. */
    val tripId: String? = null
)

@Serializable
data class PublishDrivingSummaryRequest(val summaries: List<DrivingSummaryDto> = emptyList())

@Serializable
data class DrivingSummariesResponse(
    val summaries: List<DrivingSummaryDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * Descriptive totals over a window, computed by the server from the summaries it holds.
 *
 * Descriptive is the whole constraint (docs/adr/0046): "you drove for 48 minutes", never a score, a
 * rating, a risk number or an inference about health, mood or dangerousness. Every field here is a
 * count or a sum of things that happened.
 */
@Serializable
data class DrivingInsightsDto(
    val driveCount: Int,
    val totalSeconds: Long,
    val totalMeters: Int?,
    val longestDriveMeters: Int?,
    val longestDriveSeconds: Long?,
    @Serializable(InstantIso::class) val from: Instant,
    @Serializable(InstantIso::class) val to: Instant
)

object DrivingLimits {
    const val MAX_SUMMARIES_PER_UPLOAD = 50
    const val MAX_HISTORY = 100
    const val DEFAULT_HISTORY = 30

    /**
     * How long the server keeps a summary. Longer than the device's seven days, because surviving a
     * reinstall is the reason the server holds one at all; short enough that a year of routine is not
     * sitting there waiting to be asked for.
     */
    const val RETENTION_DAYS = 90L
}

object DrivingReasons {
    const val MALFORMED = "DrivingMalformed"
    const val TOO_MANY = "DrivingTooMany"
    const val NOT_FOUND = "DrivingNotFound"
    /** The circle named for sharing driving mode is not one the person is an active member of. */
    const val NOT_A_MEMBER = "DrivingNotAMember"
}

/**
 * Whether a person is in driving mode, and the one circle they chose to tell (2026-10-31).
 *
 * The phone sends its whole current state each time, so a retry or a reordering cannot leave the
 * server half-updated. Only the fact and its start: never where, how fast, or for how long a drive
 * went — the same line ADR 0025 drew for the device-local grant this carries to other phones.
 */
@Serializable
data class DrivingPresenceRequest(
    /** The circle that may see it; null keeps driving mode private. */
    val circleId: String? = null,
    val active: Boolean,
    /** When driving mode started; required when [active], absent otherwise. */
    @Serializable(InstantIso::class) val since: Instant? = null
)

@Serializable
data class MemberDrivingDto(
    val accountId: String,
    val active: Boolean,
    @Serializable(InstantIso::class) val since: Instant? = null
)

/** The active members of a circle who chose to let it see their driving mode, and whether they are driving. */
@Serializable
data class CircleDrivingResponse(
    val members: List<MemberDrivingDto> = emptyList(),
    @Serializable(InstantIso::class) val serverTime: Instant
)

/**
 * Somebody's recent trail, as a person they share with may read it (2026-11-29): points captured since the reader's
 * grant began, within the server's retention, oldest first. Precision is each point's own (an approximate sharer's
 * trail is approximate).
 */
@Serializable
data class MemberHistoryResponse(
    val accountId: String,
    @Serializable(InstantIso::class) val since: Instant,
    val points: List<HistoryPointDto>,
    @Serializable(InstantIso::class) val serverTime: Instant
)

@Serializable
data class HistoryPointDto(
    val latitude: Double,
    val longitude: Double,
    @Serializable(InstantIso::class) val capturedAt: Instant,
    val accuracyMeters: Float?,
    val precision: String
)
