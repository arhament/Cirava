package com.cirava.app.domain.calls

import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.UiText
import com.cirava.app.R
import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.CallEndReasons
import com.cirava.contract.v1.CallLimits
import com.cirava.contract.v1.CallMedia as WireMedia
import com.cirava.contract.v1.CallReasons
import com.cirava.contract.v1.CallStates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.util.UUID

sealed interface CallPhase {
    data object Idle : CallPhase
    /** Gathering this phone's network candidates; the server does not know about the call yet. */
    data object Preparing : CallPhase
    /** Placed; ringing on the other phone. */
    data class Calling(val call: CallDto) : CallPhase
    data class Incoming(val call: CallDto) : CallPhase
    /** Answered; the media path is being found. [connectedSince] is set when it had been connected and dropped. */
    data class Connecting(val call: CallDto, val connectedSince: Instant? = null) : CallPhase {
        val reconnecting: Boolean get() = connectedSince != null
    }
    /** The peer connection itself said so, at [since]. */
    data class Connected(val call: CallDto, val since: Instant) : CallPhase
    data class Ended(val callId: String?, val ending: CallEnding, val message: UiText? = null) : CallPhase
}

enum class CallEnding {
    YouHungUp, TheyHungUp, YouDeclined, TheyDeclined, YouCancelled, TheyCancelled,
    /** Rang on this phone and nobody answered. */
    Missed,
    /** This phone rang them and nobody answered. */
    NoAnswer,
    /** Neither phone confirmed the call for a minute. */
    Lost,
    /** The two phones could not reach each other, or the media failed. */
    CouldNotConnect,
    Busy,
    Refused,
    Unreachable
}

data class CallState(
    val phase: CallPhase = CallPhase.Idle,
    val video: Boolean = false,
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
    val cameraOn: Boolean = true,
    /** Whether a relay exists for this call; null before it is known. False means "same network only". */
    val relayAvailable: Boolean? = null
) {
    /** The other person's account id, while there is a call to have one. */
    fun peer(me: String?): String? = when (val p = phase) {
        is CallPhase.Calling -> p.call.calleeId
        is CallPhase.Incoming -> p.call.callerId
        is CallPhase.Connecting -> p.call.other(me)
        is CallPhase.Connected -> p.call.other(me)
        else -> null
    }

    private fun CallDto.other(me: String?) = if (callerId == me) calleeId else callerId
}

/**
 * This phone's side of a call (docs/adr/0050).
 *
 * The rule this class exists to keep: **"Connected" is said only after the peer connection reports
 * connected.** Before that the call is calling, ringing or connecting, whatever the server says; a
 * media failure ends the call as "couldn't connect" and tells the server so, rather than leaving a
 * screen that looks like a call with nothing on the line.
 *
 * The server is read, never assumed: a realtime frame or push only prompts a fresh read, and while a
 * call is ringing the phone also re-reads every two seconds, so a lost frame cannot leave a phone
 * ringing for a call that was cancelled.
 */
class CallController(
    private val gateway: CallsGateway?,
    private val mediaFactory: CallMediaFactory,
    private val me: () -> String?,
    private val signals: Flow<CallSignal>,
    private val scope: CoroutineScope,
    private val clock: Clock
) {
    private val mutable = MutableStateFlow(CallState())
    val state: StateFlow<CallState> = mutable.asStateFlow()
    val available: Boolean get() = gateway != null

    private val lock = Mutex()
    private var media: CallMedia? = null
    // Two sets, because they end differently: the phase's jobs (ring polling, heartbeat, connect timeout)
    // are replaced when the phase moves on; the media watcher lives exactly as long as the media does.
    private val jobs = ArrayList<Job>()
    private val mediaJobs = ArrayList<Job>()
    private var started = false

    fun start() {
        if (started || gateway == null) return
        started = true
        scope.launch { signals.collect { onSignal(it) } }
    }

    fun place(conversationId: String, video: Boolean) {
        val gateway = gateway ?: return
        if (!idle()) return
        mutable.value = CallState(CallPhase.Preparing, video = video, cameraOn = video)
        scope.launch {
            lock.withLock {
                val ice = when (val r = gateway.iceServers()) {
                    is CallResult.Ok -> r.value
                    is CallResult.Refused -> return@launch endLocked(null, CallEnding.Refused, r.message.raw())
                    CallResult.Unreachable -> return@launch endLocked(null, CallEnding.Unreachable)
                }
                mutable.update { it.copy(relayAvailable = ice.relayAvailable) }
                val media = mediaFactory.create().also { media = it }
                watchMedia(media)
                val offer = try {
                    media.createOffer(ice, video)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@launch endLocked(null, CallEnding.CouldNotConnect, res(R.string.call_media_failed))
                }
                val id = UUID.randomUUID().toString()
                when (val r = gateway.start(id, conversationId, if (video) WireMedia.VIDEO else WireMedia.AUDIO, offer)) {
                    is CallResult.Ok -> {
                        mutable.update { it.copy(phase = CallPhase.Calling(r.value)) }
                        pollWhileRinging(r.value.callId)
                    }
                    is CallResult.Refused -> endLocked(null, if (r.reason == CallReasons.BUSY) CallEnding.Busy else CallEnding.Refused, r.message.raw())
                    CallResult.Unreachable -> endLocked(null, CallEnding.Unreachable)
                }
            }
        }
    }

    fun accept() {
        val gateway = gateway ?: return
        val incoming = state.value.phase as? CallPhase.Incoming ?: return
        val offer = incoming.call.offerSdp ?: return
        val video = incoming.call.media == WireMedia.VIDEO
        scope.launch {
            lock.withLock {
                if (state.value.phase != incoming) return@launch
                cancelJobs()
                val ice = when (val r = gateway.iceServers()) {
                    is CallResult.Ok -> r.value
                    is CallResult.Refused -> return@launch endLocked(incoming.call.callId, CallEnding.Refused, r.message.raw(), tell = true)
                    CallResult.Unreachable -> return@launch endLocked(incoming.call.callId, CallEnding.Unreachable)
                }
                mutable.update { it.copy(video = video, cameraOn = video, relayAvailable = ice.relayAvailable) }
                val media = mediaFactory.create().also { media = it }
                watchMedia(media)
                val answer = try {
                    media.answerOffer(ice, offer, video)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@launch endLocked(incoming.call.callId, CallEnding.CouldNotConnect, res(R.string.call_media_failed), tell = true)
                }
                when (val r = gateway.answer(incoming.call.callId, answer)) {
                    is CallResult.Ok -> enterConnecting(r.value)
                    is CallResult.Refused -> refreshLocked(incoming.call.callId)
                    CallResult.Unreachable -> endLocked(incoming.call.callId, CallEnding.Unreachable)
                }
            }
        }
    }

    fun decline() = hangUp()

    fun hangUp() {
        val gateway = gateway ?: return
        val callId = currentCallId() ?: return
        scope.launch {
            lock.withLock {
                val phase = state.value.phase
                val ending = when (phase) {
                    is CallPhase.Incoming -> CallEnding.YouDeclined
                    is CallPhase.Calling -> CallEnding.YouCancelled
                    else -> CallEnding.YouHungUp
                }
                gateway.end(callId, CallEndReasons.HANGUP)
                endLocked(callId, ending)
            }
        }
    }

    fun toggleMute() {
        val muted = !state.value.muted
        media?.setMicrophoneEnabled(!muted)
        mutable.update { it.copy(muted = muted) }
    }

    fun toggleSpeaker() {
        val on = !state.value.speakerOn
        media?.setSpeakerOn(on)
        mutable.update { it.copy(speakerOn = on) }
    }

    fun toggleCamera() {
        if (!state.value.video) return
        val on = !state.value.cameraOn
        media?.setCameraEnabled(on)
        mutable.update { it.copy(cameraOn = on) }
    }

    /** Leaves the "call ended" screen. */
    fun dismiss() {
        if (state.value.phase is CallPhase.Ended) mutable.value = CallState()
    }

    // ---- internals --------------------------------------------------------------------------------

    private fun idle() = state.value.phase.let { it is CallPhase.Idle || it is CallPhase.Ended }

    private fun currentCallId(): String? = when (val p = state.value.phase) {
        is CallPhase.Calling -> p.call.callId
        is CallPhase.Incoming -> p.call.callId
        is CallPhase.Connecting -> p.call.callId
        is CallPhase.Connected -> p.call.callId
        else -> null
    }

    /** Also called, and awaited, for a push: the process may stop as soon as the caller returns. */
    suspend fun onSignal(signal: CallSignal) {
        val gateway = gateway ?: return
        lock.withLock {
            if (signal.callId == currentCallId()) return@withLock refreshLocked(signal.callId)
            if (!idle()) return@withLock
            // Someone ringing this phone: read it rather than believe the frame.
            val call = (gateway.get(signal.callId) as? CallResult.Ok)?.value ?: return@withLock
            if (call.state == CallStates.RINGING && call.calleeId == me() && call.offerSdp != null) {
                mutable.value = CallState(CallPhase.Incoming(call), video = call.media == WireMedia.VIDEO)
                pollWhileRinging(call.callId)
            }
        }
    }

    /** What the server says now, applied. Called under the lock. */
    private suspend fun refreshLocked(callId: String) {
        val gateway = gateway ?: return
        val call = when (val r = gateway.get(callId)) {
            is CallResult.Ok -> r.value
            else -> return
        }
        val phase = state.value.phase
        when (call.state) {
            CallStates.RINGING -> Unit
            CallStates.ACTIVE -> if (phase is CallPhase.Calling) {
                val answer = call.answerSdp ?: return
                try {
                    media?.applyAnswer(answer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    gateway.end(callId, CallEndReasons.FAILED)
                    return endLocked(callId, CallEnding.CouldNotConnect)
                }
                enterConnecting(call)
            }
            else -> endLocked(callId, endingOf(call))
        }
    }

    private fun endingOf(call: CallDto): CallEnding {
        val mine = call.endedBy == me()
        return when (call.state) {
            CallStates.DECLINED -> if (mine) CallEnding.YouDeclined else CallEnding.TheyDeclined
            CallStates.CANCELLED -> if (mine) CallEnding.YouCancelled else CallEnding.TheyCancelled
            CallStates.MISSED -> if (call.callerId == me()) CallEnding.NoAnswer else CallEnding.Missed
            CallStates.ENDED -> if (mine) CallEnding.YouHungUp else CallEnding.TheyHungUp
            CallStates.LOST -> CallEnding.Lost
            else -> CallEnding.CouldNotConnect
        }
    }

    private fun enterConnecting(call: CallDto) {
        cancelJobs()
        mutable.update { it.copy(phase = CallPhase.Connecting(call)) }
        val gateway = gateway ?: return
        // Heartbeat while live; the server ends a call neither phone confirms.
        jobs += scope.launch {
            while (true) {
                delay(CallLimits.HEARTBEAT_SECONDS * 1_000)
                val r = gateway.heartbeat(call.callId)
                if (r is CallResult.Refused && r.reason == CallReasons.NOT_LIVE) {
                    lock.withLock { refreshLocked(call.callId) }
                    return@launch
                }
            }
        }
        // A media path that is not found in time is a failed call, said as one.
        jobs += scope.launch {
            delay(CONNECT_TIMEOUT_MILLIS)
            lock.withLock {
                if ((state.value.phase as? CallPhase.Connecting)?.reconnecting == false) failLocked(call.callId)
            }
        }
    }

    private fun watchMedia(media: CallMedia) {
        mediaJobs += scope.launch {
            media.connection.collect { c ->
                lock.withLock {
                    if (this@CallController.media !== media) return@withLock
                    when (val phase = state.value.phase) {
                        is CallPhase.Connecting -> when (c) {
                            // Reconnected after a drop keeps the original start, so the elapsed time is the call's.
                            MediaConnection.Connected -> mutable.update { it.copy(phase = CallPhase.Connected(phase.call, phase.connectedSince ?: clock.instant())) }
                            MediaConnection.Failed -> failLocked(phase.call.callId)
                            else -> Unit
                        }
                        is CallPhase.Connected -> when (c) {
                            MediaConnection.Disconnected -> mutable.update { it.copy(phase = CallPhase.Connecting(phase.call, connectedSince = phase.since)) }
                            MediaConnection.Failed -> failLocked(phase.call.callId)
                            else -> Unit
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private suspend fun failLocked(callId: String) {
        gateway?.end(callId, CallEndReasons.FAILED)
        endLocked(callId, CallEnding.CouldNotConnect)
    }

    private fun pollWhileRinging(callId: String) {
        jobs += scope.launch {
            while (true) {
                delay(RING_POLL_MILLIS)
                lock.withLock {
                    val phase = state.value.phase
                    if (phase !is CallPhase.Calling && phase !is CallPhase.Incoming) return@launch
                    refreshLocked(callId)
                }
            }
        }
    }

    private suspend fun endLocked(callId: String?, ending: CallEnding, message: UiText? = null, tell: Boolean = false) {
        if (tell && callId != null) gateway?.end(callId, CallEndReasons.FAILED)
        cancelJobs()
        mediaJobs.forEach { it.cancel() }
        mediaJobs.clear()
        media?.close()
        media = null
        mutable.update { it.copy(phase = CallPhase.Ended(callId, ending, message)) }
    }

    /** Cancels the phase's jobs. One of them may be the caller; it stops at its next suspension, after finishing this step. */
    private fun cancelJobs() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    companion object {
        const val RING_POLL_MILLIS = 2_000L
        const val CONNECT_TIMEOUT_MILLIS = 20_000L
    }
}
