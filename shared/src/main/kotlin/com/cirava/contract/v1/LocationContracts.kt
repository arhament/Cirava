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
    val bearingDegrees: Float? = null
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
    val freshness: String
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

    @Serializable @SerialName("pong") data object Pong : RealtimeServerFrame()
    /** The server is closing this connection and says why: "Unauthorized", "SessionEnded", "TooManyConnections", "Replaced". */
    @Serializable @SerialName("closing") data class Closing(val reason: String) : RealtimeServerFrame()
}

object RealtimeLimits {
    const val MAX_SUBSCRIPTIONS_PER_CONNECTION = 20
    const val MAX_CONNECTIONS_PER_DEVICE = 1
    const val MAX_FRAME_BYTES = 8 * 1024
}
