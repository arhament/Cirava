package com.cirava.app.features.calls

import com.cirava.app.core.text.UiText
import com.cirava.app.core.text.res
import com.cirava.app.core.text.raw
import com.cirava.app.core.text.resolve
import com.cirava.app.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.cirava.app.core.design.CiravaSpacing
import com.cirava.app.data.calls.WebRtcCallMedia
import com.cirava.app.domain.calls.CallEnding
import com.cirava.app.domain.calls.CallPhase
import com.cirava.app.domain.calls.CallState
import kotlinx.coroutines.delay
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.time.Duration
import java.time.Instant

/**
 * The call (docs/adr/0050). The words on it follow the controller's phase and nothing else: "Calling",
 * "Ringing", "Connecting" until the peer connection says connected, and only then "Connected" with a
 * clock that starts at that moment.
 */
@Composable
fun CallScreen(
    state: CallState,
    me: String?,
    names: Map<String, String>,
    media: WebRtcCallMedia?,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onHangUp: () -> Unit,
    onMute: () -> Unit,
    onSpeaker: () -> Unit,
    onCamera: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    // An ended call no longer carries the other person; keep the one this screen was showing, so "Call cancelled" is
    // said of them, not of "Someone in your circles" (two phones, 2026-11-28).
    var lastPeer by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }
    state.peer(me)?.let { lastPeer = it }
    val peer = lastPeer?.let { names[it] ?: com.cirava.app.domain.identity.PersonNames.of(com.cirava.app.domain.identity.AccountId(it)) } ?: CallCopy.SOMEONE.resolve()
    val context = LocalContext.current
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    val incomingVideo = (state.phase as? CallPhase.Incoming)?.call?.media == com.cirava.contract.v1.CallMedia.VIDEO
    val askToAnswer = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) { permissionMessage = null; onAccept() }
        else permissionMessage = CallCopy.NEED_MICROPHONE_TO_ANSWER.resolve(context)
    }
    Scaffold(modifier = modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier.fillMaxSize().padding(inner).padding(CiravaSpacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CiravaSpacing.md)
        ) {
            val phase = state.phase
            if (state.video && (phase is CallPhase.Connected || phase is CallPhase.Connecting) && media != null) {
                VideoArea(media, state.cameraOn, Modifier.weight(1f).fillMaxWidth())
            } else {
                Box(Modifier.weight(1f))
            }
            Text(peer, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
            Text(CallCopy.status(phase).resolve(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            if (phase is CallPhase.Connected) Elapsed(phase.since)
            CallCopy.detail(phase, state.relayAvailable)?.let {
                Text(it.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            permissionMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
            Box(Modifier.weight(1f))
            when (phase) {
                is CallPhase.Incoming -> Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.lg)) {
                    OutlinedButton(onClick = onDecline) { Text(stringResource(R.string.call_decline)) }
                    Button(onClick = {
                        val needed = listOfNotNull(Manifest.permission.RECORD_AUDIO, if (incomingVideo) Manifest.permission.CAMERA else null)
                        if (needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) onAccept()
                        else askToAnswer.launch(needed.toTypedArray())
                    }) { Text(stringResource(R.string.call_answer)) }
                }
                is CallPhase.Ended -> Button(onClick = onClose) { Text(stringResource(R.string.call_close)) }
                CallPhase.Idle -> Unit
                else -> {
                    if (phase is CallPhase.Connecting || phase is CallPhase.Connected) {
                        Row(horizontalArrangement = Arrangement.spacedBy(CiravaSpacing.sm)) {
                            OutlinedButton(onClick = onMute) { Text(if (state.muted) stringResource(R.string.call_unmute) else stringResource(R.string.call_mute)) }
                            OutlinedButton(onClick = onSpeaker) { Text(if (state.speakerOn) stringResource(R.string.call_earpiece) else stringResource(R.string.call_speaker)) }
                            if (state.video) OutlinedButton(onClick = onCamera) { Text(if (state.cameraOn) stringResource(R.string.call_camera_off) else stringResource(R.string.call_camera_on)) }
                        }
                    }
                    Button(
                        onClick = onHangUp,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.height(56.dp)
                    ) { Text(if (phase is CallPhase.Calling) stringResource(R.string.call_cancel) else stringResource(R.string.call_end_call)) }
                }
            }
        }
    }
}

@Composable
private fun Elapsed(since: Instant) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
    Text(CallCopy.elapsed(Duration.ofMillis((now - since.toEpochMilli()).coerceAtLeast(0))), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun VideoArea(media: WebRtcCallMedia, cameraOn: Boolean, modifier: Modifier) {
    val remote by media.remoteVideo.collectAsState()
    val local by media.localVideo.collectAsState()
    Box(modifier) {
        TrackView(media, remote, mirror = false, Modifier.fillMaxSize())
        if (cameraOn) TrackView(media, local, mirror = true, Modifier.size(120.dp, 160.dp).align(Alignment.BottomEnd))
    }
}

@Composable
private fun TrackView(media: WebRtcCallMedia, track: VideoTrack?, mirror: Boolean, modifier: Modifier) {
    if (track == null) return
    val context = LocalContext.current
    val renderer = remember(track) { SurfaceViewRenderer(context).apply { init(media.eglContext, null); setMirror(mirror) } }
    DisposableEffect(track) {
        track.addSink(renderer)
        onDispose { track.removeSink(renderer); renderer.release() }
    }
    AndroidView(factory = { renderer }, modifier = modifier)
}

/** The words, testable without composing anything. */
object CallCopy {
    val SOMEONE: UiText = res(R.string.call_copy_someone_someone_in_your_circles)
    val NEED_MICROPHONE_TO_ANSWER: UiText = res(R.string.call_copy_need_microphone_to_answer_cirava_needs_the_microphone_to)
    val NEED_MICROPHONE_TO_CALL: UiText = res(R.string.call_copy_need_microphone_to_call_cirava_needs_the_microphone_to)

    fun status(phase: CallPhase): UiText = when (phase) {
        CallPhase.Idle -> UiText.Raw("")
        CallPhase.Preparing -> res(R.string.call_copy_status_preparing)
        is CallPhase.Calling -> res(R.string.call_copy_status_calling)
        is CallPhase.Incoming -> if (phase.call.media == com.cirava.contract.v1.CallMedia.VIDEO) res(R.string.call_copy_status_incoming) else res(R.string.call_copy_status_call)
        is CallPhase.Connecting -> if (phase.reconnecting) res(R.string.call_copy_status_connecting) else res(R.string.call_copy_status_connecting_2)
        is CallPhase.Connected -> res(R.string.call_copy_status_connected)
        is CallPhase.Ended -> ended(phase.ending)
    }

    fun detail(phase: CallPhase, relayAvailable: Boolean?): UiText? = when {
        phase is CallPhase.Ended -> phase.message ?: if (phase.ending == CallEnding.CouldNotConnect && relayAvailable == false) NO_RELAY else null
        (phase is CallPhase.Calling || phase is CallPhase.Connecting) && relayAvailable == false -> NO_RELAY
        else -> null
    }

    val NO_RELAY: UiText = res(R.string.call_copy_no_relay_this_server_has_no_relay)

    fun ended(ending: CallEnding): UiText = when (ending) {
        CallEnding.YouHungUp -> res(R.string.call_copy_ended_you_hung_up)
        CallEnding.TheyHungUp -> res(R.string.call_copy_ended_they_hung_up)
        CallEnding.YouDeclined -> res(R.string.call_copy_ended_you_declined)
        CallEnding.TheyDeclined -> res(R.string.call_copy_ended_they_declined)
        CallEnding.YouCancelled -> res(R.string.call_copy_ended_you_cancelled)
        CallEnding.TheyCancelled -> res(R.string.call_copy_ended_they_cancelled)
        CallEnding.Missed -> res(R.string.call_copy_ended_missed)
        CallEnding.NoAnswer -> res(R.string.call_copy_ended_no_answer)
        CallEnding.Lost -> res(R.string.call_copy_ended_lost)
        CallEnding.CouldNotConnect -> res(R.string.call_copy_ended_could_not_connect)
        CallEnding.Busy -> res(R.string.call_copy_ended_busy)
        CallEnding.Refused -> res(R.string.call_copy_ended_refused)
        CallEnding.Unreachable -> res(R.string.call_copy_ended_unreachable)
    }

    fun elapsed(d: Duration): String {
        val s = d.seconds
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}

/**
 * Placing a call from anywhere: asks for the microphone (and camera, for video) at the moment of the
 * tap, and places the call only once they are granted. Returns null where this build has no calls.
 */
@Composable
fun rememberCallPlacer(viewModel: CallViewModel?, onPlaced: () -> Unit, onDenied: (String) -> Unit): ((conversationId: String, video: Boolean) -> Unit)? {
    if (viewModel == null || !viewModel.available) return null
    val context = LocalContext.current
    var pending by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val (conversation, video) = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (granted[Manifest.permission.RECORD_AUDIO] == true) { viewModel.place(conversation, video && granted[Manifest.permission.CAMERA] == true); onPlaced() }
        else onDenied(CallCopy.NEED_MICROPHONE_TO_CALL.resolve(context))
    }
    return { conversation, video ->
        val needed = listOfNotNull(Manifest.permission.RECORD_AUDIO, if (video) Manifest.permission.CAMERA else null)
        if (needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) { viewModel.place(conversation, video); onPlaced() }
        else { pending = conversation to video; ask.launch(needed.toTypedArray()) }
    }
}
