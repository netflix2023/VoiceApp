package com.voice.shell.service

import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.audio.AudioInputRoute
import com.voice.shell.network.ConnectionState
import com.voice.shell.wake.ShellMode
import com.voice.shell.wake.VoicePhase
import kotlinx.coroutines.flow.StateFlow

data class TranscriptEntry(
    val role: String,
    val text: String,
    val isFinal: Boolean,
)

data class ShellState(
    val isServiceRunning: Boolean = false,
    val mode: ShellMode = ShellMode.IDLE_WAKE,
    val phase: VoicePhase = VoicePhase.IDLE,
    val activeInput: AudioInputRoute = AudioInputRoute(),
    val inputPreference: AudioInputPreference = AudioInputPreference.AUTO,
    val isCapturing: Boolean = false,
    val isMediaDucked: Boolean = false,
    val isLoopbackActive: Boolean = false,
    val loopbackOnWake: Boolean = true,
    val vadLevel: Float = 0f,
    val lastError: String? = null,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val serverUrl: String = "",
    val voiceId: String = "assistant",
    val thinkingSummary: String? = null,
    val transcripts: List<TranscriptEntry> = emptyList(),
)

/**
 * Public facade exposed by [VoiceForegroundService] (via Binder) to UI and accessibility layers.
 * Owns lifecycle coordination across audio capture, audio feedback, wake detection, mode state, and transport.
 */
interface VoiceServiceController {
    val state: StateFlow<ShellState>

    suspend fun startSession(mode: ShellMode = ShellMode.IDLE_WAKE): Result<Unit>
    suspend fun stopSession()
    suspend fun setMode(mode: ShellMode)
    suspend fun setPushToTalk(active: Boolean)
    fun setPreferredInput(preference: AudioInputPreference)
    fun setLoopbackOnWake(enabled: Boolean)
    fun triggerManualWake()
    suspend fun runEchoLoopback(durationMs: Long = 3_000L): Result<Unit>
    fun triggerBargeIn()
    fun connectServer(serverUrl: String, authToken: String? = null)
    fun disconnectServer()
    fun setVoice(voiceId: String)
    fun sendTextInput(text: String): Boolean
    fun release()
}
