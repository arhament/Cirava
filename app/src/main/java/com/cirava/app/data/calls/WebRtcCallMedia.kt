package com.cirava.app.data.calls

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.cirava.app.domain.calls.CallMedia
import com.cirava.app.domain.calls.CallMediaFactory
import com.cirava.app.domain.calls.IceConfig
import com.cirava.app.domain.calls.MediaConnection
import com.cirava.contract.v1.CallLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WebRTC on this phone (docs/adr/0050): one peer connection, this phone's microphone (and camera, for
 * a video call), and the other phone's tracks. The connection state reported is the peer connection's
 * own; nothing here decides a call is connected.
 *
 * Descriptions are returned only once ICE gathering has completed (bounded at
 * [CallLimits.GATHER_SECONDS]), so each carries its candidates and nothing has to trickle.
 */
class WebRtcCallMedia(
    private val context: Context,
    private val egl: EglBase,
    private val factory: PeerConnectionFactory
) : CallMedia {

    private val mutableConnection = MutableStateFlow(MediaConnection.New)
    override val connection: StateFlow<MediaConnection> = mutableConnection.asStateFlow()

    private val localVideoFlow = MutableStateFlow<VideoTrack?>(null)
    private val remoteVideoFlow = MutableStateFlow<VideoTrack?>(null)
    /** For the call screen's renderers. Null on an audio call, and until the other phone's arrives. */
    val localVideo: StateFlow<VideoTrack?> = localVideoFlow.asStateFlow()
    val remoteVideo: StateFlow<VideoTrack?> = remoteVideoFlow.asStateFlow()
    val eglContext: EglBase.Context get() = egl.eglBaseContext

    private var peer: PeerConnection? = null
    private var gathered = CompletableDeferred<Unit>()
    // Gathering counts as finished only after it was seen running: a COMPLETE reported before any
    // gathering (seen on the answering side) would otherwise send a description with no address at all.
    @Volatile private var gatheringStarted = false
    @Volatile private var candidates = 0
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var capturer: CameraVideoCapturer? = null
    private var textures: SurfaceTextureHelper? = null
    private val audio = context.getSystemService(AudioManager::class.java)
    private var previousMode: Int? = null

    override suspend fun createOffer(ice: IceConfig, video: Boolean): String = logged("offer") {
        withPath(ice, video) { pc ->
            val offer = pc.awaitCreate { o -> pc.createOffer(o, MediaConstraints()) }
            pc.awaitSet { o -> pc.setLocalDescription(o, offer) }
        }
    }

    override suspend fun answerOffer(ice: IceConfig, offerSdp: String, video: Boolean): String = logged("answer") {
        withPath(ice, video) { pc ->
            pc.awaitSet { o -> pc.setRemoteDescription(o, SessionDescription(SessionDescription.Type.OFFER, offerSdp)) }
            val answer = pc.awaitCreate { o -> pc.createAnswer(o, MediaConstraints()) }
            pc.awaitSet { o -> pc.setLocalDescription(o, answer) }
        }
    }

    /**
     * Builds the peer connection, runs [describe], and returns the description once candidates are
     * gathered. WebRTC learns this phone's networks asynchronously after its factory starts, so a peer
     * connection made in that first moment can finish gathering with nothing; then only the connection
     * is rebuilt (the microphone and camera tracks are kept) and gathering tried again. Three empty
     * gathers is a real absence of a network path and is reported as one.
     */
    private suspend fun withPath(ice: IceConfig, video: Boolean, describe: suspend (PeerConnection) -> Unit): String {
        ensureTracks(video)
        repeat(PATH_ATTEMPTS) { attempt ->
            val pc = open(ice)
            describe(pc)
            gatheredDescription(pc)?.let { return it }
            Log.i(TAG, "no candidates on attempt ${attempt + 1}; rebuilding the connection")
            pc.dispose(); peer = null
            kotlinx.coroutines.delay(PATH_RETRY_MILLIS)
        }
        error("no network path was found on this phone")
    }

    override suspend fun applyAnswer(answerSdp: String) {
        val pc = peer ?: error("no call")
        pc.awaitSet { o -> pc.setRemoteDescription(o, SessionDescription(SessionDescription.Type.ANSWER, answerSdp)) }
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        audioTrack?.setEnabled(enabled)
    }

    override fun setSpeakerOn(on: Boolean) {
        val audio = audio ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (on) {
                audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { audio.setCommunicationDevice(it) }
            } else {
                audio.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        }
    }

    override fun setCameraEnabled(enabled: Boolean) {
        localVideoFlow.value?.setEnabled(enabled)
        if (enabled) capturer?.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS) else runCatching { capturer?.stopCapture() }
    }

    override fun close() {
        mutableConnection.value = MediaConnection.Closed
        runCatching { capturer?.stopCapture() }
        capturer?.dispose(); capturer = null
        textures?.dispose(); textures = null
        peer?.dispose(); peer = null
        localVideoFlow.value?.dispose(); localVideoFlow.value = null
        remoteVideoFlow.value = null
        videoSource?.dispose(); videoSource = null
        audioTrack?.dispose(); audioTrack = null
        audioSource?.dispose(); audioSource = null
        previousMode?.let { audio?.mode = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio?.clearCommunicationDevice()
    }

    // ---- internals --------------------------------------------------------------------------------

    /** Logs why a description could not be made — the reason only, never a description or an address. */
    private inline fun <T> logged(what: String, block: () -> T): T = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed: ${e.javaClass.simpleName}: ${e.message}")
        throw e
    }

    /** The microphone (and camera) tracks, made once per call however many times the connection is rebuilt. */
    private fun ensureTracks(video: Boolean) {
        if (audioTrack != null) return
        audio?.let { previousMode = it.mode; it.mode = AudioManager.MODE_IN_COMMUNICATION }
        audioSource = factory.createAudioSource(MediaConstraints())
        audioTrack = factory.createAudioTrack("cirava-audio", audioSource)
        if (video) startCamera()
    }

    private fun open(ice: IceConfig): PeerConnection {
        check(peer == null) { "one peer connection per call" }
        val servers = ice.servers.map { s ->
            PeerConnection.IceServer.builder(s.urls).apply {
                s.username?.let { setUsername(it) }
                s.credential?.let { setPassword(it) }
            }.createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        gathered = CompletableDeferred()
        gatheringStarted = false
        candidates = 0
        val pc = factory.createPeerConnection(config, observer) ?: error("the peer connection could not be created")
        peer = pc
        audioTrack?.let { pc.addTrack(it, listOf(STREAM)) }
        localVideoFlow.value?.let { pc.addTrack(it, listOf(STREAM)) }
        return pc
    }

    private fun startCamera() {
        val enumerator = Camera2Enumerator(context)
        val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) } ?: enumerator.deviceNames.firstOrNull() ?: error("no camera")
        val capturer = enumerator.createCapturer(name, null).also { capturer = it }
        val source = factory.createVideoSource(capturer.isScreencast).also { videoSource = it }
        val helper = SurfaceTextureHelper.create("cirava-camera", egl.eglBaseContext).also { textures = it }
        capturer.initialize(helper, context, source.capturerObserver)
        capturer.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
        localVideoFlow.value = factory.createVideoTrack("cirava-video", source)
    }

    /** The description with its candidates, or null when gathering found none — it could connect to nothing. */
    private suspend fun gatheredDescription(pc: PeerConnection): String? {
        withTimeoutOrNull(CallLimits.GATHER_SECONDS * 1_000) { gathered.await() }
        val sdp = pc.localDescription?.description ?: error("no local description")
        Log.i(TAG, "gathering finished: state=${pc.iceGatheringState()} candidates=$candidates")
        return sdp.takeIf { it.contains("a=candidate") }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            mutableConnection.value = when (newState) {
                PeerConnection.PeerConnectionState.NEW -> MediaConnection.New
                PeerConnection.PeerConnectionState.CONNECTING -> MediaConnection.Connecting
                PeerConnection.PeerConnectionState.CONNECTED -> MediaConnection.Connected
                PeerConnection.PeerConnectionState.DISCONNECTED -> MediaConnection.Disconnected
                PeerConnection.PeerConnectionState.FAILED -> MediaConnection.Failed
                PeerConnection.PeerConnectionState.CLOSED -> MediaConnection.Closed
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            Log.i(TAG, "ice gathering: $state")
            if (state == PeerConnection.IceGatheringState.GATHERING) gatheringStarted = true
            if (state == PeerConnection.IceGatheringState.COMPLETE && (gatheringStarted || candidates > 0)) gathered.complete(Unit)
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            (transceiver.receiver.track() as? VideoTrack)?.let { remoteVideoFlow.value = it }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate) {
            // Counted, never logged: a candidate is a network address.
            candidates++
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private suspend fun PeerConnection.awaitCreate(start: (SdpObserver) -> Unit): SessionDescription =
        suspendCancellableCoroutine { k ->
            start(object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) = k.resume(description)
                override fun onCreateFailure(error: String) = k.resumeWithException(IllegalStateException("create: $error"))
                override fun onSetSuccess() = Unit
                override fun onSetFailure(error: String) = Unit
            })
        }

    private suspend fun PeerConnection.awaitSet(start: (SdpObserver) -> Unit): Unit =
        suspendCancellableCoroutine { k ->
            start(object : SdpObserver {
                override fun onSetSuccess() = k.resume(Unit)
                override fun onSetFailure(error: String) = k.resumeWithException(IllegalStateException("set: $error"))
                override fun onCreateSuccess(description: SessionDescription) = Unit
                override fun onCreateFailure(error: String) = Unit
            })
        }

    /**
     * The process-wide WebRTC setup: initialised once, shared by every call. Holding one factory keeps
     * the audio device module and codecs from being rebuilt per call.
     */
    class Factory(private val context: Context) : CallMediaFactory {
        private val egl: EglBase by lazy { EglBase.create() }
        private val factory: PeerConnectionFactory by lazy {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            PeerConnectionFactory.builder()
                .setAudioDeviceModule(JavaAudioDeviceModule.builder(context).createAudioDeviceModule())
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
        }

        /** The media of the call in progress, for the screen's video renderers; null between calls. */
        val current = MutableStateFlow<WebRtcCallMedia?>(null)

        override fun create(): CallMedia = WebRtcCallMedia(context, egl, factory).also { current.value = it }
    }

    private companion object {
        const val TAG = "CiravaCall"
        const val STREAM = "cirava"
        const val PATH_ATTEMPTS = 3
        const val PATH_RETRY_MILLIS = 700L
        const val CAPTURE_WIDTH = 1280
        const val CAPTURE_HEIGHT = 720
        const val CAPTURE_FPS = 30
    }
}
