package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.time.Instant

/**
 * Calls over Cirava's own API (docs/adr/0050).
 *
 * The media is never on this wire: it flows between the two phones, encrypted by them. What is here is
 * the call's state and the two session descriptions the phones exchange to find each other. A
 * description is returned only to the *other* participant, only while it is still useful, and is gone
 * from the server once the call ends.
 */
@Serializable
data class StartCallRequest(
    /** Chosen by the caller's phone, so a retried start is the same call. */
    val callId: String,
    val conversationId: String,
    /** [CallMedia]. */
    val media: String,
    /** The caller's complete SDP offer, ICE candidates included (no trickle). */
    val offerSdp: String
)

@Serializable
data class AnswerCallRequest(val answerSdp: String)

@Serializable
data class EndCallRequest(
    /** [CallEndReasons]: the person hung up, or their phone could not connect. */
    val reason: String = CallEndReasons.HANGUP
)

@Serializable
data class CallDto(
    val callId: String,
    val conversationId: String,
    val callerId: String,
    val calleeId: String,
    /** [CallMedia]. */
    val media: String,
    /** [CallStates]. */
    val state: String,
    @Serializable(InstantIso::class) val createdAt: Instant,
    @Serializable(InstantIso::class) val answeredAt: Instant? = null,
    @Serializable(InstantIso::class) val endedAt: Instant? = null,
    val endedBy: String? = null,
    /** The caller's offer: present only for the callee, only while ringing. */
    val offerSdp: String? = null,
    /** The callee's answer: present only for the caller, only while live. */
    val answerSdp: String? = null
)

@Serializable
data class CallResponse(val call: CallDto, @Serializable(InstantIso::class) val serverTime: Instant)

@Serializable
data class CallsResponse(val calls: List<CallDto>, @Serializable(InstantIso::class) val serverTime: Instant)

@Serializable
data class IceServerDto(val urls: List<String>, val username: String? = null, val credential: String? = null)

@Serializable
data class IceServersResponse(
    val servers: List<IceServerDto>,
    /** Whether a relay (TURN) is configured. Without one a call connects only where the phones can reach each other directly. */
    val relayAvailable: Boolean,
    @Serializable(InstantIso::class) val serverTime: Instant
)

object CallMedia {
    const val AUDIO = "Audio"
    const val VIDEO = "Video"
}

object CallStates {
    const val RINGING = "Ringing"
    const val ACTIVE = "Active"
    const val DECLINED = "Declined"
    const val CANCELLED = "Cancelled"
    const val MISSED = "Missed"
    const val ENDED = "Ended"
    const val LOST = "Lost"
    const val FAILED = "Failed"

    val LIVE = setOf(RINGING, ACTIVE)
}

object CallEndReasons {
    const val HANGUP = "hangup"
    const val FAILED = "failed"
}

/** What a realtime frame or push says happened; the phone reads the call itself to learn the rest. */
object CallEvents {
    const val RINGING = "ringing"
    const val ANSWERED = "answered"
    const val ENDED = "ended"
}

object CallReasons {
    const val CALL_NOT_FOUND = "CallNotFound"
    /** One of the two is already in a call. */
    const val BUSY = "CallBusy"
    /** The call has moved on (answered elsewhere, ended, expired). */
    const val NOT_LIVE = "CallNotLive"
}

object CallLimits {
    const val RING_SECONDS = 45L
    const val HEARTBEAT_SECONDS = 20L
    const val LOST_AFTER_SECONDS = 60L
    const val GATHER_SECONDS = 5L
    const val MAX_SDP_CHARS = 32_768
    const val HISTORY_DAYS = 30L
    const val HISTORY_LIMIT = 50
}
