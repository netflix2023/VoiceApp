package com.voice.shell.network

import com.voice.shell.audio.PcmAudioFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
}

sealed interface ClientEvent {
    val id: String?

    data class SessionStart(
        val mode: String,
        val voiceId: String = "assistant",
        val privateMode: Boolean = false,
        val sampleRateHz: Int = PcmAudioFormat.SAMPLE_RATE_HZ,
        val channels: Int = PcmAudioFormat.CHANNEL_COUNT,
        val encoding: String = "pcm_s16le",
        val chunkMs: Int = PcmAudioFormat.FRAME_DURATION_MS,
        val chunkBytes: Int = PcmAudioFormat.FRAME_BYTES,
        override val id: String? = null,
    ) : ClientEvent

    data class SessionStop(
        val reason: String = "user",
        override val id: String? = null,
    ) : ClientEvent

    data class ModeSet(
        val mode: String,
        override val id: String? = null,
    ) : ClientEvent

    data class VoiceSet(
        val voiceId: String,
        override val id: String? = null,
    ) : ClientEvent

    data class EndOfUtterance(override val id: String? = null) : ClientEvent

    data class BargeIn(
        val source: String = "vad",
        override val id: String? = null,
    ) : ClientEvent

    data class TextInput(
        val text: String,
        override val id: String? = null,
    ) : ClientEvent

    data class ConfirmResponse(
        val requestId: String,
        val approved: Boolean,
        override val id: String? = null,
    ) : ClientEvent

    data class RpcResult(
        val requestId: String,
        val ok: Boolean,
        val resultJson: String = "{}",
        val error: String? = null,
        override val id: String? = null,
    ) : ClientEvent

    data class Ping(override val id: String? = null) : ClientEvent
}

sealed interface ServerMessage {
    data class AudioChunk(val pcm: ByteArray) : ServerMessage {
        override fun equals(other: Any?): Boolean =
            this === other || (other is AudioChunk && pcm.contentEquals(other.pcm))

        override fun hashCode(): Int = pcm.contentHashCode()
    }

    data class SessionReady(
        val sessionId: String,
        val activeMode: String,
        val voiceId: String,
        val id: String? = null,
    ) : ServerMessage

    data class StateChanged(
        val state: String,
        val id: String? = null,
    ) : ServerMessage

    data class AudioStop(
        val reason: String,
        val id: String? = null,
    ) : ServerMessage

    data class CuePlay(
        val cue: String,
        val id: String? = null,
    ) : ServerMessage

    data class ThinkingStatus(
        val summary: String,
        val id: String? = null,
    ) : ServerMessage

    data class VoiceChanged(
        val voiceId: String,
        val name: String = voiceId,
        val id: String? = null,
    ) : ServerMessage

    data class ModeChanged(
        val mode: String,
        val id: String? = null,
    ) : ServerMessage

    data class Transcript(
        val role: String,
        val text: String,
        val isFinal: Boolean,
        val id: String? = null,
    ) : ServerMessage

    data class ConfirmRequest(
        val requestId: String,
        val action: String,
        val summary: String,
        val riskLevel: String,
        val id: String? = null,
    ) : ServerMessage

    data class RpcRequest(
        val requestId: String,
        val method: String,
        val paramsJson: String,
        val id: String? = null,
    ) : ServerMessage

    data class Error(
        val code: String,
        val message: String,
        val recoverable: Boolean,
        val id: String? = null,
    ) : ServerMessage

    data class Pong(val id: String? = null) : ServerMessage

    data class Unknown(val type: String, val rawJson: String) : ServerMessage
}

/**
 * Deep-module WebSocket transport contract (`wss://` Modal primary or `ws://` LAN/Tailscale).
 * Owns binary 16 kHz PCM framing, JSON envelope codec, optional Bearer auth, backoff reconnect, and cleanup.
 */
interface VoiceTransport {
    val connectionState: StateFlow<ConnectionState>
    val incoming: Flow<ServerMessage>

    fun connect(serverUrl: String, authToken: String? = null)
    fun disconnect()
    fun sendAudio(pcmFrame: ByteArray): Boolean
    fun sendEvent(event: ClientEvent): Boolean
    fun release()
}
