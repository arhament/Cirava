package com.cirava.app.data.location.cloud

import com.cirava.contract.v1.RealtimeClientFrame
import com.cirava.contract.v1.RealtimeServerFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/** What the stream is doing, for the status line and for the sync's decisions. */
sealed interface RealtimeState {
    data object Disconnected : RealtimeState
    data object Connecting : RealtimeState
    data class Connected(val connectionId: String) : RealtimeState
    /** The server closed it and said why ("SessionEnded", "Unauthorized", "Replaced"); no reconnect until told. */
    data class Closed(val reason: String) : RealtimeState
}

/**
 * One WebSocket to `/v1/realtime` (docs/adr/0039), OkHttp's own — the engine the app
 * already uses. The access token goes in the first frame, never the URL. Frames come
 * out as they are; the repository decides what they mean and applies the monotonic
 * rule. Reconnecting is the sync's decision, with the backoff in [RealtimeBackoff]:
 * this class does one connection at a time and reports how it ended.
 */
class RealtimeLocationDataSource(private val baseUrl: String, private val client: OkHttpClient = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build()) {
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }
    private val mutableState = MutableStateFlow<RealtimeState>(RealtimeState.Disconnected)
    val state: StateFlow<RealtimeState> = mutableState.asStateFlow()
    private val received = MutableSharedFlow<RealtimeServerFrame>(extraBufferCapacity = 256)
    val frames: Flow<RealtimeServerFrame> = received.asSharedFlow()
    @Volatile private var socket: WebSocket? = null

    fun connect(accessToken: String, circleIds: Collection<String>) {
        disconnect()
        mutableState.value = RealtimeState.Connecting
        val url = baseUrl.trimEnd('/').replaceFirst("http", "ws") + "/v1/realtime"
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(json.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Auth(accessToken)))
                circleIds.forEach { webSocket.send(json.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Subscribe(it))) }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { json.decodeFromString(RealtimeServerFrame.serializer(), text) }.getOrNull() ?: return
                when (frame) {
                    is RealtimeServerFrame.Ready -> mutableState.value = RealtimeState.Connected(frame.connectionId)
                    is RealtimeServerFrame.Closing -> mutableState.value = RealtimeState.Closed(frame.reason)
                    else -> Unit
                }
                received.tryEmit(frame)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (mutableState.value !is RealtimeState.Closed) mutableState.value = RealtimeState.Disconnected
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (mutableState.value !is RealtimeState.Closed) mutableState.value = RealtimeState.Disconnected
            }
        })
    }

    fun subscribe(circleId: String) { socket?.send(json.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Subscribe(circleId))) }
    fun unsubscribe(circleId: String) { socket?.send(json.encodeToString(RealtimeClientFrame.serializer(), RealtimeClientFrame.Unsubscribe(circleId))) }

    fun disconnect() {
        socket?.close(1000, "bye")
        socket = null
        if (mutableState.value !is RealtimeState.Closed) mutableState.value = RealtimeState.Disconnected
    }
}

/** Bounded exponential backoff: 1 s, 2 s, 4 s … 60 s; reset after a connection held for a while. */
class RealtimeBackoff(private val maxMillis: Long = 60_000, private val stableMillis: Long = 30_000) {
    private var attempt = 0
    fun next(): Long = minOf(maxMillis, 1_000L shl attempt.coerceIn(0, 6)).also { attempt++ }
    fun connectedFor(millis: Long) { if (millis >= stableMillis) attempt = 0 }
    fun reset() { attempt = 0 }
    val attempts: Int get() = attempt
}
