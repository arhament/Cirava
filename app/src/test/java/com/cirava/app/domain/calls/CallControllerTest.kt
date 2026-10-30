package com.cirava.app.domain.calls

import com.cirava.contract.v1.CallDto
import com.cirava.contract.v1.CallEndReasons
import com.cirava.contract.v1.CallEvents
import com.cirava.contract.v1.CallLimits
import com.cirava.contract.v1.CallMedia as Media
import com.cirava.contract.v1.CallReasons
import com.cirava.contract.v1.CallStates
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * This phone's side of a call (docs/adr/0050). The promise under test: "Connected" appears only after
 * the peer connection says so; a media failure ends the call as one and tells the server; every other
 * ending is read from the server, not assumed; a ring nobody answered cannot be left ringing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallControllerTest {
    private val me = "11111111-1111-1111-1111-111111111111"
    private val them = "22222222-2222-2222-2222-222222222222"
    private val conversation = "33333333-3333-3333-3333-333333333333"
    private val now = Instant.parse("2026-10-30T09:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private class FakeMedia : CallMedia {
        override val connection = MutableStateFlow(MediaConnection.New)
        val calls = ArrayList<String>()
        var micEnabled = true
        var closed = false
        override suspend fun createOffer(ice: IceConfig, video: Boolean) = "v=0 offer".also { calls += "offer(video=$video)" }
        override suspend fun answerOffer(ice: IceConfig, offerSdp: String, video: Boolean) = "v=0 answer".also { calls += "answer($offerSdp)" }
        override suspend fun applyAnswer(answerSdp: String) { calls += "apply($answerSdp)" }
        override fun setMicrophoneEnabled(enabled: Boolean) { micEnabled = enabled }
        override fun setSpeakerOn(on: Boolean) = Unit
        override fun setCameraEnabled(enabled: Boolean) = Unit
        override fun close() { closed = true }
    }

    private inner class FakeGateway : CallsGateway {
        var server: CallDto? = null
        val ends = ArrayList<Pair<String, String>>()
        var heartbeats = 0
        var startResult: CallResult<CallDto>? = null
        override suspend fun iceServers() = CallResult.Ok(IceConfig(emptyList(), relayAvailable = false))
        override suspend fun start(callId: String, conversationId: String, media: String, offerSdp: String): CallResult<CallDto> {
            startResult?.let { return it }
            return CallResult.Ok(dto(callId, me, them, CallStates.RINGING).also { server = it })
        }
        override suspend fun get(callId: String): CallResult<CallDto> = server?.let { CallResult.Ok(it) } ?: CallResult.Refused("no", CallReasons.CALL_NOT_FOUND)
        override suspend fun answer(callId: String, answerSdp: String): CallResult<CallDto> {
            server = server!!.copy(state = CallStates.ACTIVE, offerSdp = null)
            return CallResult.Ok(server!!)
        }
        override suspend fun end(callId: String, reason: String): CallResult<CallDto> {
            ends += callId to reason
            return CallResult.Ok(server!!)
        }
        override suspend fun heartbeat(callId: String): CallResult<CallDto> { heartbeats++; return CallResult.Ok(server!!) }
        override suspend fun history() = CallResult.Ok(emptyList<CallDto>())
    }

    private fun dto(id: String, caller: String, callee: String, state: String, offer: String? = null, answer: String? = null, endedBy: String? = null) =
        CallDto(id, conversation, caller, callee, Media.AUDIO, state, now, endedBy = endedBy, offerSdp = offer, answerSdp = answer)

    private val gateway = FakeGateway()
    private val media = FakeMedia()
    private val signals = MutableSharedFlow<CallSignal>(extraBufferCapacity = 8)

    private fun TestScope.controller() = CallController(gateway, { media }, { me }, signals, backgroundScope, clock).also { it.start(); runCurrent() }

    private val CallController.phase get() = state.value.phase

    @Test
    fun `an outgoing call says Connected only when the peer connection does`() = runTest {
        val c = controller()
        c.place(conversation, video = false); runCurrent()
        val calling = c.phase as CallPhase.Calling
        assertEquals(false, c.state.value.relayAvailable)

        gateway.server = gateway.server!!.copy(state = CallStates.ACTIVE, answerSdp = "v=0 answer")
        signals.emit(CallSignal(calling.call.callId, CallEvents.ANSWERED)); runCurrent()
        assertTrue("answered is not connected", c.phase is CallPhase.Connecting)
        assertEquals(listOf("offer(video=false)", "apply(v=0 answer)"), media.calls)

        media.connection.value = MediaConnection.Connecting; runCurrent()
        assertTrue(c.phase is CallPhase.Connecting)
        media.connection.value = MediaConnection.Connected; runCurrent()
        assertEquals(CallPhase.Connected(gateway.server!!, now), c.phase)
    }

    @Test
    fun `a lost frame does not leave the caller waiting, the ring is re-read`() = runTest {
        val c = controller()
        c.place(conversation, video = false); runCurrent()
        gateway.server = gateway.server!!.copy(state = CallStates.ACTIVE, answerSdp = "v=0 answer")
        advanceTimeBy(CallController.RING_POLL_MILLIS + 1); runCurrent()
        assertTrue(c.phase is CallPhase.Connecting)
    }

    @Test
    fun `a media failure ends the call as could not connect, and tells the server`() = runTest {
        val c = controller()
        c.place(conversation, video = false); runCurrent()
        val id = (c.phase as CallPhase.Calling).call.callId
        gateway.server = gateway.server!!.copy(state = CallStates.ACTIVE, answerSdp = "v=0 answer")
        signals.emit(CallSignal(id, CallEvents.ANSWERED)); runCurrent()
        media.connection.value = MediaConnection.Failed; runCurrent()
        assertEquals(CallPhase.Ended(id, CallEnding.CouldNotConnect), c.phase)
        assertEquals(listOf(id to CallEndReasons.FAILED), gateway.ends)
        assertTrue(media.closed)
    }

    @Test
    fun `a path never found within twenty seconds is a failed call, not an endless Connecting`() = runTest {
        val c = controller()
        c.place(conversation, video = false); runCurrent()
        val id = (c.phase as CallPhase.Calling).call.callId
        gateway.server = gateway.server!!.copy(state = CallStates.ACTIVE, answerSdp = "v=0 answer")
        signals.emit(CallSignal(id, CallEvents.ANSWERED)); runCurrent()
        advanceTimeBy(CallController.CONNECT_TIMEOUT_MILLIS + 1); runCurrent()
        assertEquals(CallPhase.Ended(id, CallEnding.CouldNotConnect), c.phase)
        assertEquals(CallEndReasons.FAILED, gateway.ends.single().second)
    }

    @Test
    fun `an incoming call is read from the server, answered with the offer it carried, and heartbeats while live`() = runTest {
        val c = controller()
        gateway.server = dto("call-1", them, me, CallStates.RINGING, offer = "v=0 their-offer")
        signals.emit(CallSignal("call-1", CallEvents.RINGING)); runCurrent()
        assertTrue(c.phase is CallPhase.Incoming)
        c.accept(); runCurrent()
        assertEquals(listOf("answer(v=0 their-offer)"), media.calls)
        assertTrue(c.phase is CallPhase.Connecting)
        media.connection.value = MediaConnection.Connected; runCurrent()
        assertTrue(c.phase is CallPhase.Connected)
        advanceTimeBy(CallLimits.HEARTBEAT_SECONDS * 1_000 * 2 + 1); runCurrent()
        assertEquals(2, gateway.heartbeats)
    }

    @Test
    fun `a frame claiming a call for somebody else rings nothing`() = runTest {
        val c = controller()
        gateway.server = dto("call-2", them, "44444444-4444-4444-4444-444444444444", CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-2", CallEvents.RINGING)); runCurrent()
        assertEquals(CallPhase.Idle, c.phase)
    }

    @Test
    fun `a ring that was cancelled stops ringing here even if the frame was lost`() = runTest {
        val c = controller()
        gateway.server = dto("call-3", them, me, CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-3", CallEvents.RINGING)); runCurrent()
        gateway.server = gateway.server!!.copy(state = CallStates.CANCELLED, offerSdp = null, endedBy = them)
        advanceTimeBy(CallController.RING_POLL_MILLIS + 1); runCurrent()
        assertEquals(CallPhase.Ended("call-3", CallEnding.TheyCancelled), c.phase)
    }

    @Test
    fun `the other person hanging up is reported as them, and the media closes`() = runTest {
        val c = controller()
        gateway.server = dto("call-4", them, me, CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-4", CallEvents.RINGING)); runCurrent()
        c.accept(); runCurrent()
        media.connection.value = MediaConnection.Connected; runCurrent()
        gateway.server = gateway.server!!.copy(state = CallStates.ENDED, endedBy = them)
        signals.emit(CallSignal("call-4", CallEvents.ENDED)); runCurrent()
        assertEquals(CallPhase.Ended("call-4", CallEnding.TheyHungUp), c.phase)
        assertTrue(media.closed)
    }

    @Test
    fun `declining and cancelling are said as what they are`() = runTest {
        val c = controller()
        gateway.server = dto("call-5", them, me, CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-5", CallEvents.RINGING)); runCurrent()
        c.decline(); runCurrent()
        assertEquals(CallPhase.Ended("call-5", CallEnding.YouDeclined), c.phase)
        assertEquals(listOf("call-5" to CallEndReasons.HANGUP), gateway.ends)

        c.dismiss()
        c.place(conversation, video = false); runCurrent()
        val id = (c.phase as CallPhase.Calling).call.callId
        c.hangUp(); runCurrent()
        assertEquals(CallPhase.Ended(id, CallEnding.YouCancelled), c.phase)
    }

    @Test
    fun `a busy person is reported as busy, not as a failed connection`() = runTest {
        gateway.startResult = CallResult.Refused("One of you is already in a call.", CallReasons.BUSY)
        val c = controller()
        c.place(conversation, video = false); runCurrent()
        assertEquals(CallEnding.Busy, (c.phase as CallPhase.Ended).ending)
    }

    @Test
    fun `a drop after connecting is Reconnecting, and coming back keeps the call's start time`() = runTest {
        val c = controller()
        gateway.server = dto("call-6", them, me, CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-6", CallEvents.RINGING)); runCurrent()
        c.accept(); runCurrent()
        media.connection.value = MediaConnection.Connected; runCurrent()
        val since = (c.phase as CallPhase.Connected).since
        media.connection.value = MediaConnection.Disconnected; runCurrent()
        assertTrue((c.phase as CallPhase.Connecting).reconnecting)
        advanceTimeBy(CallController.CONNECT_TIMEOUT_MILLIS + 1); runCurrent()
        assertTrue("a reconnect is not timed out as a first connect", c.phase is CallPhase.Connecting)
        media.connection.value = MediaConnection.Connected; runCurrent()
        assertEquals(since, (c.phase as CallPhase.Connected).since)
    }

    @Test
    fun `mute turns the microphone track off`() = runTest {
        val c = controller()
        gateway.server = dto("call-7", them, me, CallStates.RINGING, offer = "v=0 x")
        signals.emit(CallSignal("call-7", CallEvents.RINGING)); runCurrent()
        c.accept(); runCurrent()
        c.toggleMute()
        assertEquals(false, media.micEnabled)
        assertTrue(c.state.value.muted)
    }
}
