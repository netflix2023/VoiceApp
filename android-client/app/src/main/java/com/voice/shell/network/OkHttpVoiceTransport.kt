package com.voice.shell.network

import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal fun computeBackoffDelayMs(attempt: Int, baseMs: Long, maxMs: Long): Long {
    val safeAttempt = attempt.coerceIn(0, 20)
    val multiplier = 1L shl safeAttempt
    return min(baseMs * multiplier, maxMs)
}

internal object ProtocolJsonCodec {

    fun encodeClientEvent(event: ClientEvent): String {
        val (type, payload) = when (event) {
            is ClientEvent.SessionStart -> "session.start" to buildJsonObject {
                put("mode", event.mode)
                put("voice_id", event.voiceId)
                put("private_mode", event.privateMode)
                put(
                    "audio_format",
                    buildJsonObject {
                        put("sample_rate", event.sampleRateHz)
                        put("channels", event.channels)
                        put("encoding", event.encoding)
                        put("chunk_ms", event.chunkMs)
                        put("chunk_bytes", event.chunkBytes)
                    },
                )
            }

            is ClientEvent.SessionStop -> "session.stop" to buildJsonObject {
                put("reason", event.reason)
            }

            is ClientEvent.ModeSet -> "mode.set" to buildJsonObject {
                put("mode", event.mode)
            }

            is ClientEvent.VoiceSet -> "voice.set" to buildJsonObject {
                put("voice_id", event.voiceId)
            }

            is ClientEvent.EndOfUtterance -> "end_of_utterance" to buildJsonObject {}

            is ClientEvent.BargeIn -> "barge_in" to buildJsonObject {
                put("source", event.source)
            }

            is ClientEvent.TextInput -> "text.input" to buildJsonObject {
                put("text", event.text)
            }

            is ClientEvent.ConfirmResponse -> "confirm.response" to buildJsonObject {
                put("request_id", event.requestId)
                put("approved", event.approved)
            }

            is ClientEvent.RpcResult -> "rpc.result" to buildJsonObject {
                put("request_id", event.requestId)
                put("ok", event.ok)
                val parsedResult = runCatching { Json.parseToJsonElement(event.resultJson) }
                    .getOrElse { buildJsonObject {} }
                put("result", parsedResult)
                if (event.error != null) {
                    put("error", event.error)
                } else {
                    put("error", JsonNull)
                }
            }

            is ClientEvent.Ping -> "ping" to buildJsonObject {}
        }

        return buildJsonObject {
            put("type", type)
            event.id?.let { put("id", it) }
            put("payload", payload)
        }.toString()
    }

    fun decodeServerMessage(rawJson: String): ServerMessage = try {
        val root = Json.parseToJsonElement(rawJson).jsonObject
        val type = root["type"]?.jsonPrimitive?.contentOrNull
            ?: return ServerMessage.Error("invalid_json", "Missing event type", recoverable = true)
        val id = root["id"]?.jsonPrimitive?.contentOrNull
        val payload = root["payload"] as? JsonObject ?: buildJsonObject {}

        when (type) {
            "session.ready" -> ServerMessage.SessionReady(
                sessionId = payload.requireString("session_id"),
                activeMode = payload.requireString("active_mode"),
                voiceId = payload.requireString("voice_id"),
                id = id,
            )

            "state.changed" -> ServerMessage.StateChanged(
                state = payload.requireString("state"),
                id = id,
            )

            "audio.stop" -> ServerMessage.AudioStop(
                reason = payload["reason"]?.jsonPrimitive?.contentOrNull ?: "cancel",
                id = id,
            )

            "cue.play" -> ServerMessage.CuePlay(
                cue = payload.requireString("cue"),
                id = id,
            )

            "thinking.status" -> ServerMessage.ThinkingStatus(
                summary = payload.requireString("summary"),
                id = id,
            )

            "voice.changed" -> {
                val voiceId = payload.requireString("voice_id")
                ServerMessage.VoiceChanged(
                    voiceId = voiceId,
                    name = payload["name"]?.jsonPrimitive?.contentOrNull ?: voiceId,
                    id = id,
                )
            }

            "mode.changed" -> ServerMessage.ModeChanged(
                mode = payload.requireString("mode"),
                id = id,
            )

            "transcript.partial" -> ServerMessage.Transcript(
                role = payload.requireString("role"),
                text = payload.requireString("text"),
                isFinal = false,
                id = id,
            )

            "transcript.final" -> ServerMessage.Transcript(
                role = payload.requireString("role"),
                text = payload.requireString("text"),
                isFinal = true,
                id = id,
            )

            "confirm.request" -> ServerMessage.ConfirmRequest(
                requestId = payload.requireString("request_id"),
                action = payload.requireString("action"),
                summary = payload.requireString("summary"),
                riskLevel = payload.requireString("risk_level"),
                id = id,
            )

            "rpc.request" -> ServerMessage.RpcRequest(
                requestId = payload.requireString("request_id"),
                method = payload.requireString("method"),
                paramsJson = payload["params"]?.toString() ?: "{}",
                id = id,
            )

            "error" -> ServerMessage.Error(
                code = payload.requireString("code"),
                message = payload.requireString("message"),
                recoverable = payload["recoverable"]?.jsonPrimitive?.booleanOrNull ?: true,
                id = id,
            )

            "pong" -> ServerMessage.Pong(id = id)

            else -> ServerMessage.Unknown(type = type, rawJson = rawJson)
        }
    } catch (e: Exception) {
        ServerMessage.Error(
            code = "invalid_json",
            message = e.message ?: "Malformed JSON control frame",
            recoverable = true,
        )
    }

    private fun JsonObject.requireString(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing string field '$key'")
}

/**
 * OkHttp-backed [VoiceTransport] supporting Modal `wss://` and local `ws://` endpoints,
 * 20s WebSocket keepalive pings, generation-guarded reconnects, and clean shutdown.
 */
class OkHttpVoiceTransport internal constructor(
    private val client: OkHttpClient,
    private val ownsClient: Boolean,
    private val backoffBaseMs: Long,
    private val backoffMaxMs: Long,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VoiceTransport {

    constructor(
        backoffBaseMs: Long = DEFAULT_BACKOFF_BASE_MS,
        backoffMaxMs: Long = DEFAULT_BACKOFF_MAX_MS,
    ) : this(
        client = defaultOkHttpClient(),
        ownsClient = true,
        backoffBaseMs = backoffBaseMs,
        backoffMaxMs = backoffMaxMs,
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _incoming = MutableSharedFlow<ServerMessage>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val incoming: Flow<ServerMessage> = _incoming.asSharedFlow()

    private var activeSocket: WebSocket? = null
    private var activeUrl: String? = null
    private var activeAuthToken: String? = null
    private var connectionGeneration: Long = 0L
    private var reconnectAttempt: Int = 0
    private var reconnectJob: Job? = null
    private var manualDisconnect: Boolean = false
    private var released: Boolean = false

    override fun connect(serverUrl: String, authToken: String?) {
        val cleanToken = authToken?.trim()?.takeIf { it.isNotEmpty() }
        val request = try {
            buildRequest(serverUrl, cleanToken)
        } catch (e: IllegalArgumentException) {
            _incoming.tryEmit(
                ServerMessage.Error(
                    code = "invalid_url",
                    message = e.message ?: "Invalid WebSocket URL",
                    recoverable = false,
                ),
            )
            return
        }

        val socketToCancel: WebSocket?
        synchronized(lock) {
            if (released) return
            manualDisconnect = false
            activeUrl = serverUrl
            activeAuthToken = cleanToken
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            socketToCancel = activeSocket
            activeSocket = null
            val gen = ++connectionGeneration
            _connectionState.value = ConnectionState.CONNECTING
            activeSocket = client.newWebSocket(request, SocketListener(gen))
        }
        socketToCancel?.cancel()
    }

    override fun disconnect() {
        val socketToClose: WebSocket?
        synchronized(lock) {
            manualDisconnect = true
            connectionGeneration += 1
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            activeAuthToken = null
            socketToClose = activeSocket
            activeSocket = null
            _connectionState.value = ConnectionState.DISCONNECTED
        }
        socketToClose?.close(NORMAL_CLOSURE_CODE, "Client disconnected")
    }

    override fun sendAudio(pcmFrame: ByteArray): Boolean {
        if (pcmFrame.isEmpty() || (pcmFrame.size and 1) != 0) return false
        val socket = synchronized(lock) {
            if (released || _connectionState.value != ConnectionState.CONNECTED) null else activeSocket
        } ?: return false
        return socket.send(pcmFrame.toByteString())
    }

    override fun sendEvent(event: ClientEvent): Boolean {
        val socket = synchronized(lock) {
            if (released || _connectionState.value != ConnectionState.CONNECTED) null else activeSocket
        } ?: return false
        return socket.send(ProtocolJsonCodec.encodeClientEvent(event))
    }

    override fun release() {
        synchronized(lock) {
            if (released) return
            released = true
        }
        disconnect()
        scope.cancel()
        if (ownsClient) {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }

    private fun handleDisconnectLocked(generation: Long) {
        if (generation != connectionGeneration) return
        activeSocket = null
        if (released || manualDisconnect) {
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }

        val delayMs = computeBackoffDelayMs(reconnectAttempt, backoffBaseMs, backoffMaxMs)
        reconnectAttempt += 1
        _connectionState.value = ConnectionState.RECONNECTING
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (released || manualDisconnect || generation != connectionGeneration) return@synchronized
                val url = activeUrl ?: return@synchronized
                val request = runCatching { buildRequest(url, activeAuthToken) }.getOrNull() ?: return@synchronized
                val nextGen = ++connectionGeneration
                _connectionState.value = ConnectionState.CONNECTING
                activeSocket = client.newWebSocket(request, SocketListener(nextGen))
            }
        }
    }

    private inner class SocketListener(
        private val generation: Long,
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val stale = synchronized(lock) {
                if (released || manualDisconnect || generation != connectionGeneration) {
                    true
                } else {
                    reconnectAttempt = 0
                    _connectionState.value = ConnectionState.CONNECTED
                    false
                }
            }
            if (stale) {
                webSocket.close(NORMAL_CLOSURE_CODE, "Stale connection")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val active = synchronized(lock) { !released && generation == connectionGeneration }
            if (active) {
                _incoming.tryEmit(ServerMessage.AudioChunk(bytes.toByteArray()))
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val active = synchronized(lock) { !released && generation == connectionGeneration }
            if (active) {
                _incoming.tryEmit(ProtocolJsonCodec.decodeServerMessage(text))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE_CODE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                handleDisconnectLocked(generation)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(lock) {
                if (generation == connectionGeneration && !released && !manualDisconnect) {
                    _incoming.tryEmit(
                        ServerMessage.Error(
                            code = "transport_failure",
                            message = t.message ?: "WebSocket connection failed",
                            recoverable = true,
                        ),
                    )
                }
                handleDisconnectLocked(generation)
            }
        }
    }

    private fun buildRequest(url: String, authToken: String?): Request =
        Request.Builder()
            .url(url)
            .apply {
                if (!authToken.isNullOrBlank()) {
                    header("Authorization", "Bearer $authToken")
                }
            }
            .build()

    companion object {
        private const val NORMAL_CLOSURE_CODE = 1000
        private const val KEEP_ALIVE_PING_SECONDS = 20L
        private const val CONNECT_TIMEOUT_SECONDS = 60L
        const val DEFAULT_BACKOFF_BASE_MS = 1_000L
        const val DEFAULT_BACKOFF_MAX_MS = 30_000L

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(KEEP_ALIVE_PING_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .build()
    }
}
