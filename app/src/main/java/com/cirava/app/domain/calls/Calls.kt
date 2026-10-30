package com.cirava.app.domain.calls

import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.IceServerDto
import kotlinx.coroutines.flow.StateFlow

/**
 * Calls (docs/adr/0050). The server holds a call's state and the two descriptions; the media goes
 * from this phone to the other one and nowhere else.
 */
interface CallsGateway {
    suspend fun iceServers(): CallResult<IceConfig>
    suspend fun start(callId: String, conversationId: String, media: String, offerSdp: String): CallResult<CallDto>
    suspend fun get(callId: String): CallResult<CallDto>
    suspend fun answer(callId: String, answerSdp: String): CallResult<CallDto>
    suspend fun end(callId: String, reason: String): CallResult<CallDto>
    suspend fun heartbeat(callId: String): CallResult<CallDto>
    suspend fun history(): CallResult<List<CallDto>>
}

sealed interface CallResult<out T> {
    data class Ok<T>(val value: T) : CallResult<T>
    /** The server said no, in its own words, with its machine reason. */
    data class Refused(val message: String, val reason: String? = null) : CallResult<Nothing>
    data object Unreachable : CallResult<Nothing>
}

data class IceConfig(val servers: List<IceServerDto>, val relayAvailable: Boolean)

/** What the peer connection itself reports. Nothing else on this phone is allowed to say "connected". */
enum class MediaConnection { New, Connecting, Connected, Disconnected, Failed, Closed }

/**
 * One call's media on this phone: WebRTC in the app, a script in tests. Descriptions returned are
 * complete — candidates gathered first — because the signalling does not trickle (decision 3).
 */
interface CallMedia {
    val connection: StateFlow<MediaConnection>
    suspend fun createOffer(ice: IceConfig, video: Boolean): String
    suspend fun answerOffer(ice: IceConfig, offerSdp: String, video: Boolean): String
    suspend fun applyAnswer(answerSdp: String)
    fun setMicrophoneEnabled(enabled: Boolean)
    fun setSpeakerOn(on: Boolean)
    fun setCameraEnabled(enabled: Boolean)
    fun close()
}

fun interface CallMediaFactory {
    fun create(): CallMedia
}

/** "Call X: something happened", from the realtime socket or a push. The phone reads the call to learn what. */
data class CallSignal(val callId: String, val event: String?)
