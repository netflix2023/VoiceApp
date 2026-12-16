package com.voice.shell.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.voice.shell.MainActivity
import com.voice.shell.R
import com.voice.shell.audio.AndroidAudioCaptureDriver
import com.voice.shell.audio.AndroidAudioFeedbackDriver
import com.voice.shell.audio.AudioCaptureDriver
import com.voice.shell.audio.AudioCue
import com.voice.shell.audio.AudioFeedbackDriver
import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.audio.PcmAudioFormat
import com.voice.shell.network.ClientEvent
import com.voice.shell.network.ConnectionState
import com.voice.shell.network.OkHttpVoiceTransport
import com.voice.shell.network.ServerMessage
import com.voice.shell.network.VoiceTransport
import com.voice.shell.wake.ModeEvent
import com.voice.shell.wake.ModeState
import com.voice.shell.wake.ModeStateMachine
import com.voice.shell.wake.ShellMode
import com.voice.shell.wake.VoicePhase
import com.voice.shell.wake.WakeDetector
import com.voice.shell.wake.calculateNormalizedRms
import com.voice.shell.wake.createDefaultWakeWordEngine
import com.voice.shell.wake.rmsToDisplayLevel
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun shouldUpdateForegroundNotification(previous: ShellState?, current: ShellState): Boolean {
    if (previous == null) return true
    return previous.isServiceRunning != current.isServiceRunning ||
        previous.mode != current.mode ||
        previous.phase != current.phase ||
        previous.activeInput != current.activeInput ||
        previous.connectionState != current.connectionState
}

internal enum class HapticCue {
    LISTENING,
    CONFIRM_NEEDED,
    ERROR,
}

internal fun interface HapticFeedback {
    fun trigger(cue: HapticCue)
}

/**
 * Pure-Kotlin coordinator implementing [VoiceServiceController] so all audio, wake, haptic,
 * and transport transitions are deterministic and JVM-testable outside Android's [Service].
 */
internal class VoiceSessionOrchestrator(
    private val captureDriver: AudioCaptureDriver,
    private val feedbackDriver: AudioFeedbackDriver,
    private val wakeDetector: WakeDetector,
    private val modeStateMachine: ModeStateMachine,
    private val hapticFeedback: HapticFeedback,
    private val transport: VoiceTransport? = null,
    private val onStateChanged: (ShellState) -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : VoiceServiceController {

    private sealed interface TtsQueueItem {
        val generation: Long

        data class Audio(override val generation: Long, val pcm: ByteArray) : TtsQueueItem
        data class TurnEnd(override val generation: Long) : TtsQueueItem
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val sessionMutex = Mutex()
    private val transcriptLock = Any()
    private val released = AtomicBoolean(false)
    private val ttsGeneration = AtomicLong(0L)
    private val ttsChannel = Channel<TtsQueueItem>(Channel.UNLIMITED)

    private val isMediaDucked = MutableStateFlow(false)
    private val inputPreference = MutableStateFlow(AudioInputPreference.AUTO)
    private val isLoopbackActive = MutableStateFlow(false)
    private val loopbackOnWake = MutableStateFlow(true)
    private val vadLevel = MutableStateFlow(0f)
    private val lastError = MutableStateFlow<String?>(null)
    private val serverUrl = MutableStateFlow("")
    private val voiceId = MutableStateFlow(DEFAULT_VOICE_ID)
    private val thinkingSummary = MutableStateFlow<String?>(null)
    private val transcripts = MutableStateFlow<List<TranscriptEntry>>(emptyList())

    private var loopbackJob: Job? = null
    @Volatile
    private var activePlayJob: Job? = null
    private var lastConnectionState: ConnectionState = transport?.connectionState?.value ?: ConnectionState.DISCONNECTED

    private val _state = MutableStateFlow(buildSnapshot())
    override val state: StateFlow<ShellState> = _state.asStateFlow()

    init {
        scope.launch {
            captureDriver.pcmFrames.collect { frame ->
                vadLevel.value = rmsToDisplayLevel(calculateNormalizedRms(frame))
                publishState()

                val snapshot = modeStateMachine.state.value
                if (snapshot.isActive &&
                    snapshot.mode == ShellMode.IDLE_WAKE &&
                    wakeDetector.isListening.value
                ) {
                    wakeDetector.processFrame(frame)
                }

                if (shouldStreamAudioUplink(snapshot)) {
                    transport?.sendAudio(frame)
                }
            }
        }

        scope.launch {
            wakeDetector.onWakeDetected.collect {
                handleWakeDetected()
            }
        }

        scope.launch {
            captureDriver.activeInput.collect {
                publishState()
            }
        }

        scope.launch {
            captureDriver.isCapturing.collect { capturing ->
                if (!capturing) {
                    vadLevel.value = 0f
                }
                publishState()
            }
        }

        scope.launch {
            for (item in ttsChannel) {
                if (released.get() || item.generation != ttsGeneration.get()) continue
                when (item) {
                    is TtsQueueItem.Audio -> {
                        if (modeStateMachine.state.value.mode == ShellMode.SILENT) continue
                        val playJob = scope.launch { feedbackDriver.playPcm(item.pcm) }
                        activePlayJob = playJob
                        try {
                            playJob.join()
                        } finally {
                            if (activePlayJob === playJob) {
                                activePlayJob = null
                            }
                        }
                    }

                    is TtsQueueItem.TurnEnd -> {
                        if (item.generation == ttsGeneration.get()) {
                            thinkingSummary.value = null
                            notifyTurnCompleted()
                        }
                    }
                }
            }
        }

        transport?.let { activeTransport ->
            scope.launch {
                activeTransport.connectionState.collect { next ->
                    val becameConnected =
                        lastConnectionState != ConnectionState.CONNECTED && next == ConnectionState.CONNECTED
                    lastConnectionState = next
                    if (becameConnected) {
                        loopbackOnWake.value = false
                        lastError.value = null
                        val currentMode = modeStateMachine.state.value
                        if (currentMode.isActive && (currentMode.mode == ShellMode.LIVE || currentMode.mode == ShellMode.SILENT)) {
                            sendSessionStartIfConnected(currentMode.mode)
                        }
                    }
                    publishState()
                }
            }

            scope.launch {
                activeTransport.incoming.collect { message ->
                    handleServerMessage(message)
                }
            }
        }
    }

    override suspend fun startSession(mode: ShellMode): Result<Unit> = sessionMutex.withLock {
        if (released.get()) {
            return@withLock Result.failure(IllegalStateException("VoiceServiceController has been released"))
        }

        lastError.value = null
        thinkingSummary.value = null
        cancelLoopbackLocked()
        modeStateMachine.dispatch(ModeEvent.SetMode(mode))
        modeStateMachine.dispatch(ModeEvent.SessionStarted)
        val result = applyModeBehaviorLocked(mode)
        if (result.isSuccess && (mode == ShellMode.LIVE || mode == ShellMode.SILENT)) {
            sendSessionStartIfConnected(mode)
        }
        return@withLock result
    }

    override suspend fun stopSession() {
        sessionMutex.withLock {
            stopSessionLocked()
        }
    }

    override suspend fun setMode(mode: ShellMode) {
        sessionMutex.withLock {
            if (released.get()) return@withLock
            cancelLoopbackLocked()
            val wasActive = modeStateMachine.state.value.isActive
            modeStateMachine.dispatch(ModeEvent.SetMode(mode))
            if (!wasActive) {
                publishState()
                return@withLock
            }
            val result = applyModeBehaviorLocked(mode)
            if (result.isSuccess && transport?.connectionState?.value == ConnectionState.CONNECTED) {
                transport.sendEvent(ClientEvent.ModeSet(mode = toWireMode(mode)))
                if (mode == ShellMode.LIVE || mode == ShellMode.SILENT) {
                    sendSessionStartIfConnected(mode)
                }
            }
        }
    }

    override suspend fun setPushToTalk(active: Boolean) {
        sessionMutex.withLock {
            if (released.get() || !modeStateMachine.state.value.isActive) return@withLock
            cancelLoopbackLocked()
            if (active) {
                wakeDetector.stopListening()
                flushTtsPlayback()
                val captureResult = captureDriver.startCapture()
                if (captureResult.isFailure) {
                    handleCaptureFailureLocked(captureResult.exceptionOrNull())
                    return@withLock
                }
                modeStateMachine.dispatch(ModeEvent.PushToTalkChanged(true))
                isMediaDucked.value = feedbackDriver.duckMedia()
                feedbackDriver.playCue(AudioCue.LISTENING)
                hapticFeedback.trigger(HapticCue.LISTENING)
                sendSessionStartIfConnected(ShellMode.PUSH_TO_TALK)
            } else {
                modeStateMachine.dispatch(ModeEvent.PushToTalkChanged(false))
                captureDriver.stopCapture()
                vadLevel.value = 0f
                if (transport?.connectionState?.value == ConnectionState.CONNECTED) {
                    transport.sendEvent(ClientEvent.EndOfUtterance())
                }
            }
            publishState()
        }
    }

    override fun setPreferredInput(preference: AudioInputPreference) {
        inputPreference.value = preference
        captureDriver.setPreferredInput(preference)
        publishState()
    }

    override fun setLoopbackOnWake(enabled: Boolean) {
        loopbackOnWake.value = enabled
        publishState()
    }

    override fun triggerManualWake() {
        if (released.get()) return
        scope.launch {
            handleWakeDetected()
        }
    }

    override suspend fun runEchoLoopback(durationMs: Long): Result<Unit> {
        val jobToAwait = sessionMutex.withLock {
            if (released.get()) {
                return@withLock null to Result.failure<Unit>(
                    IllegalStateException("VoiceServiceController has been released"),
                )
            }
            if (isLoopbackActive.value) {
                return@withLock loopbackJob to Result.success(Unit)
            }

            val wasSessionActive = modeStateMachine.state.value.isActive
            val startedCaptureLocally = !captureDriver.isCapturing.value
            if (startedCaptureLocally) {
                val captureResult = captureDriver.startCapture()
                if (captureResult.isFailure) {
                    return@withLock null to handleCaptureFailureLocked(captureResult.exceptionOrNull())
                }
            }

            wakeDetector.stopListening()
            flushTtsPlayback()
            if (wasSessionActive) {
                modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.LISTENING))
            }
            if (modeStateMachine.state.value.mode != ShellMode.SILENT) {
                isMediaDucked.value = feedbackDriver.duckMedia()
                feedbackDriver.playCue(AudioCue.LISTENING)
                hapticFeedback.trigger(HapticCue.LISTENING)
            }
            isLoopbackActive.value = true
            publishState()

            val job = scope.launch {
                executeLoopback(
                    durationMs = durationMs.coerceAtLeast(200L),
                    startedCaptureLocally = startedCaptureLocally,
                    wasSessionActive = wasSessionActive,
                )
            }
            loopbackJob = job
            job to Result.success(Unit)
        }

        val (job, initResult) = jobToAwait
        if (initResult.isFailure) return initResult
        job?.join()
        return Result.success(Unit)
    }

    override fun triggerBargeIn() {
        flushTtsPlayback()
        thinkingSummary.value = null
        loopbackJob?.cancel()
        loopbackJob = null
        isLoopbackActive.value = false

        val before = modeStateMachine.state.value
        if (!before.isActive || before.mode == ShellMode.SILENT) {
            publishState()
            return
        }

        val after = modeStateMachine.dispatch(ModeEvent.BargeIn)
        if (after.phase == VoicePhase.LISTENING && before.phase != VoicePhase.LISTENING) {
            wakeDetector.stopListening()
            isMediaDucked.value = feedbackDriver.duckMedia()
            feedbackDriver.playCue(AudioCue.LISTENING)
            hapticFeedback.trigger(HapticCue.LISTENING)
        }
        if (transport?.connectionState?.value == ConnectionState.CONNECTED) {
            transport.sendEvent(ClientEvent.BargeIn(source = "ui"))
        }
        publishState()
    }

    override fun connectServer(serverUrl: String, authToken: String?) {
        if (released.get()) return
        val cleanUrl = serverUrl.trim()
        this.serverUrl.value = cleanUrl
        lastError.value = null
        transport?.connect(cleanUrl, authToken)
        publishState()
    }

    override fun disconnectServer() {
        flushTtsPlayback()
        thinkingSummary.value = null
        val t = transport ?: run {
            publishState()
            return
        }
        if (t.connectionState.value == ConnectionState.CONNECTED) {
            t.sendEvent(ClientEvent.SessionStop(reason = "user"))
        }
        t.disconnect()
        publishState()
    }

    override fun setVoice(voiceId: String) {
        val cleanVoice = voiceId.trim()
        if (released.get() || cleanVoice.isEmpty()) return
        this.voiceId.value = cleanVoice
        if (transport?.connectionState?.value == ConnectionState.CONNECTED) {
            transport.sendEvent(ClientEvent.VoiceSet(voiceId = cleanVoice))
        }
        publishState()
    }

    override fun sendTextInput(text: String): Boolean {
        val cleanText = text.trim()
        if (released.get() || cleanText.isEmpty()) return false
        val activeTransport = transport ?: return false
        if (activeTransport.connectionState.value != ConnectionState.CONNECTED) return false

        val sent = activeTransport.sendEvent(ClientEvent.TextInput(text = cleanText))
        if (sent && modeStateMachine.state.value.isActive) {
            modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.THINKING))
            publishState()
        }
        return sent
    }

    internal fun notifyPhase(phase: VoicePhase) {
        val mode = modeStateMachine.state.value.mode
        modeStateMachine.dispatch(ModeEvent.PhaseChanged(phase))

        when (phase) {
            VoicePhase.LISTENING -> if (mode != ShellMode.SILENT) {
                feedbackDriver.playCue(AudioCue.LISTENING)
                hapticFeedback.trigger(HapticCue.LISTENING)
            }
            VoicePhase.THINKING -> if (mode != ShellMode.SILENT) {
                feedbackDriver.playCue(AudioCue.THINKING)
            }
            VoicePhase.CONFIRM_NEEDED -> {
                if (mode != ShellMode.SILENT) {
                    feedbackDriver.playCue(AudioCue.CONFIRM_NEEDED)
                }
                hapticFeedback.trigger(HapticCue.CONFIRM_NEEDED)
            }
            VoicePhase.ERROR -> {
                if (mode != ShellMode.SILENT) {
                    feedbackDriver.playCue(AudioCue.ERROR)
                }
                hapticFeedback.trigger(HapticCue.ERROR)
            }
            VoicePhase.IDLE,
            VoicePhase.SPEAKING -> Unit
        }
        publishState()
    }

    internal fun notifyTurnCompleted() {
        val next = modeStateMachine.dispatch(ModeEvent.TurnCompleted)
        if (next.mode != ShellMode.LIVE) {
            feedbackDriver.restoreMedia()
            isMediaDucked.value = false
        }
        if (next.isActive && next.mode == ShellMode.IDLE_WAKE) {
            wakeDetector.startListening()
        }
        publishState()
    }

    internal fun notifyError(message: String) {
        lastError.value = message
        val mode = modeStateMachine.state.value.mode
        modeStateMachine.dispatch(ModeEvent.Error(message))
        if (mode != ShellMode.SILENT) {
            feedbackDriver.playCue(AudioCue.ERROR)
        }
        hapticFeedback.trigger(HapticCue.ERROR)
        publishState()
    }

    override fun release() {
        if (released.getAndSet(true)) return
        ttsGeneration.incrementAndGet()
        activePlayJob?.cancel()
        activePlayJob = null
        while (ttsChannel.tryReceive().isSuccess) {
            // Drain pending queued PCM items
        }
        ttsChannel.close()
        loopbackJob?.cancel()
        loopbackJob = null
        scope.cancel()
        transport?.release()
        wakeDetector.release()
        feedbackDriver.release()
        captureDriver.release()
        isMediaDucked.value = false
        isLoopbackActive.value = false
        vadLevel.value = 0f
        thinkingSummary.value = null
        modeStateMachine.reset()
        publishState()
    }

    private fun shouldStreamAudioUplink(snapshot: ModeState): Boolean {
        val activeTransport = transport ?: return false
        return activeTransport.connectionState.value == ConnectionState.CONNECTED &&
            snapshot.isActive &&
            snapshot.mode != ShellMode.SILENT &&
            snapshot.phase != VoicePhase.IDLE &&
            !isLoopbackActive.value
    }

    private fun sendSessionStartIfConnected(mode: ShellMode) {
        val activeTransport = transport ?: return
        if (activeTransport.connectionState.value != ConnectionState.CONNECTED) return
        activeTransport.sendEvent(
            ClientEvent.SessionStart(
                mode = toWireMode(mode),
                voiceId = voiceId.value,
            ),
        )
    }

    private fun handleServerMessage(message: ServerMessage) {
        if (released.get()) return
        when (message) {
            is ServerMessage.AudioChunk -> {
                val snapshot = modeStateMachine.state.value
                if (!snapshot.isActive || snapshot.mode == ShellMode.SILENT) return
                isMediaDucked.value = feedbackDriver.duckMedia()
                ttsChannel.trySend(TtsQueueItem.Audio(ttsGeneration.get(), message.pcm))
                publishState()
            }

            is ServerMessage.AudioStop -> {
                flushTtsPlayback()
                thinkingSummary.value = null
                publishState()
            }

            is ServerMessage.SessionReady -> {
                if (message.voiceId.isNotBlank()) {
                    voiceId.value = message.voiceId
                }
                lastError.value = null
                publishState()
            }

            is ServerMessage.StateChanged -> handleRemoteStateChanged(message.state)

            is ServerMessage.CuePlay -> handleRemoteCue(message.cue)

            is ServerMessage.ThinkingStatus -> {
                thinkingSummary.value = message.summary
                publishState()
            }

            is ServerMessage.VoiceChanged -> {
                voiceId.value = message.voiceId
                publishState()
            }

            is ServerMessage.ModeChanged -> publishState()

            is ServerMessage.Transcript -> appendTranscript(
                role = message.role,
                text = message.text,
                isFinal = message.isFinal,
            )

            is ServerMessage.Error -> {
                thinkingSummary.value = null
                notifyError(message.message)
            }

            is ServerMessage.ConfirmRequest -> {
                notifyPhase(VoicePhase.CONFIRM_NEEDED)
            }

            is ServerMessage.RpcRequest,
            is ServerMessage.Pong,
            is ServerMessage.Unknown -> Unit
        }
    }

    private fun handleRemoteStateChanged(rawState: String) {
        val snapshot = modeStateMachine.state.value
        when (rawState.lowercase()) {
            "idle" -> {
                if (snapshot.phase == VoicePhase.SPEAKING || snapshot.phase == VoicePhase.THINKING) {
                    ttsChannel.trySend(TtsQueueItem.TurnEnd(ttsGeneration.get()))
                } else {
                    thinkingSummary.value = null
                    modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.IDLE))
                    publishState()
                }
            }

            "listening" -> {
                if (snapshot.phase == VoicePhase.SPEAKING) {
                    ttsChannel.trySend(TtsQueueItem.TurnEnd(ttsGeneration.get()))
                } else {
                    thinkingSummary.value = null
                    modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.LISTENING))
                    publishState()
                }
            }

            "thinking", "executing" -> {
                modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.THINKING))
                publishState()
            }

            "speaking" -> {
                thinkingSummary.value = null
                if (snapshot.mode != ShellMode.SILENT) {
                    isMediaDucked.value = feedbackDriver.duckMedia()
                }
                modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.SPEAKING))
                publishState()
            }

            "error" -> {
                thinkingSummary.value = null
                notifyError("Server reported error state")
            }
        }
    }

    private fun handleRemoteCue(rawCue: String) {
        val snapshot = modeStateMachine.state.value
        val cue = when (rawCue.lowercase()) {
            "listening" -> AudioCue.LISTENING
            "thinking" -> AudioCue.THINKING
            "done" -> AudioCue.DONE
            "error" -> AudioCue.ERROR
            "confirm_needed" -> AudioCue.CONFIRM_NEEDED
            else -> return
        }
        if (cue == AudioCue.CONFIRM_NEEDED) {
            hapticFeedback.trigger(HapticCue.CONFIRM_NEEDED)
        } else if (cue == AudioCue.ERROR) {
            hapticFeedback.trigger(HapticCue.ERROR)
        }
        if (snapshot.mode == ShellMode.SILENT) return
        if (cue == AudioCue.LISTENING && snapshot.phase == VoicePhase.LISTENING) return
        feedbackDriver.playCue(cue)
    }

    private fun appendTranscript(role: String, text: String, isFinal: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(transcriptLock) {
            val current = transcripts.value.toMutableList()
            val lastIdx = current.lastIndex
            if (lastIdx >= 0 && current[lastIdx].role == role && !current[lastIdx].isFinal) {
                current[lastIdx] = TranscriptEntry(role = role, text = clean, isFinal = isFinal)
            } else {
                current += TranscriptEntry(role = role, text = clean, isFinal = isFinal)
            }
            transcripts.value = if (current.size > MAX_TRANSCRIPT_ENTRIES) {
                current.takeLast(MAX_TRANSCRIPT_ENTRIES)
            } else {
                current
            }
        }
        publishState()
    }

    private fun flushTtsPlayback() {
        ttsGeneration.incrementAndGet()
        val job = activePlayJob
        activePlayJob = null
        job?.cancel()
        feedbackDriver.stopPlayback()
        while (ttsChannel.tryReceive().isSuccess) {
            // Drain pending queued PCM items and turn markers
        }
    }

    private suspend fun applyModeBehaviorLocked(mode: ShellMode): Result<Unit> {
        return when (mode) {
            ShellMode.IDLE_WAKE -> {
                feedbackDriver.restoreMedia()
                isMediaDucked.value = false
                val captureResult = captureDriver.startCapture()
                if (captureResult.isFailure) {
                    return handleCaptureFailureLocked(captureResult.exceptionOrNull())
                }
                wakeDetector.startListening()
                publishState()
                Result.success(Unit)
            }

            ShellMode.LIVE -> {
                wakeDetector.stopListening()
                val captureResult = captureDriver.startCapture()
                if (captureResult.isFailure) {
                    return handleCaptureFailureLocked(captureResult.exceptionOrNull())
                }
                isMediaDucked.value = feedbackDriver.duckMedia()
                feedbackDriver.playCue(AudioCue.LISTENING)
                hapticFeedback.trigger(HapticCue.LISTENING)
                publishState()
                Result.success(Unit)
            }

            ShellMode.PUSH_TO_TALK -> {
                wakeDetector.stopListening()
                feedbackDriver.restoreMedia()
                isMediaDucked.value = false
                captureDriver.stopCapture()
                vadLevel.value = 0f
                publishState()
                Result.success(Unit)
            }

            ShellMode.SILENT -> {
                wakeDetector.stopListening()
                flushTtsPlayback()
                feedbackDriver.restoreMedia()
                isMediaDucked.value = false
                captureDriver.stopCapture()
                vadLevel.value = 0f
                publishState()
                Result.success(Unit)
            }
        }
    }

    private suspend fun handleWakeDetected() {
        sessionMutex.withLock {
            val current = modeStateMachine.state.value
            if (released.get() || !current.isActive || current.mode != ShellMode.IDLE_WAKE) {
                return@withLock
            }
            wakeDetector.stopListening()
            flushTtsPlayback()
            modeStateMachine.dispatch(ModeEvent.WakeDetected)
            isMediaDucked.value = feedbackDriver.duckMedia()
            feedbackDriver.playCue(AudioCue.LISTENING)
            hapticFeedback.trigger(HapticCue.LISTENING)

            if (loopbackOnWake.value && !isLoopbackActive.value) {
                isLoopbackActive.value = true
                loopbackJob = scope.launch {
                    executeLoopback(
                        durationMs = 3_000L,
                        startedCaptureLocally = false,
                        wasSessionActive = true,
                    )
                }
            } else {
                sendSessionStartIfConnected(ShellMode.IDLE_WAKE)
            }
            publishState()
        }
    }

    private suspend fun executeLoopback(
        durationMs: Long,
        startedCaptureLocally: Boolean,
        wasSessionActive: Boolean,
    ) {
        val buffer = ByteArrayOutputStream()
        val maxBytes = ((PcmAudioFormat.SAMPLE_RATE_HZ * PcmAudioFormat.BYTES_PER_SAMPLE * durationMs) / 1000L)
            .toInt()
            .coerceAtLeast(PcmAudioFormat.FRAME_BYTES)

        try {
            withTimeoutOrNull(durationMs) {
                coroutineScope {
                    val collectJob = launch {
                        captureDriver.pcmFrames.collect { frame ->
                            buffer.write(frame)
                            if (buffer.size() >= maxBytes) {
                                this@launch.cancel()
                            }
                        }
                    }
                    collectJob.join()
                }
            }

            val recorded = buffer.toByteArray()
            if (recorded.isNotEmpty() && !released.get()) {
                val mode = modeStateMachine.state.value.mode
                if (mode != ShellMode.SILENT) {
                    feedbackDriver.playCue(AudioCue.DONE)
                }
                if (wasSessionActive) {
                    modeStateMachine.dispatch(ModeEvent.PhaseChanged(VoicePhase.SPEAKING))
                    publishState()
                }
                if (mode != ShellMode.SILENT) {
                    feedbackDriver.playPcm(recorded)
                }
            }

            isLoopbackActive.value = false
            loopbackJob = null
            if (wasSessionActive) {
                notifyTurnCompleted()
            } else {
                feedbackDriver.restoreMedia()
                isMediaDucked.value = false
                publishState()
            }
            if (startedCaptureLocally) {
                captureDriver.stopCapture()
                vadLevel.value = 0f
                publishState()
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                isLoopbackActive.value = false
                loopbackJob = null
                if (startedCaptureLocally) {
                    captureDriver.stopCapture()
                    vadLevel.value = 0f
                }
                publishState()
            }
            throw ce
        }
    }

    private suspend fun cancelLoopbackLocked() {
        val job = loopbackJob
        loopbackJob = null
        isLoopbackActive.value = false
        job?.cancelAndJoin()
    }

    private fun handleCaptureFailureLocked(error: Throwable?): Result<Unit> {
        val message = error?.message ?: "Microphone capture failed"
        wakeDetector.stopListening()
        feedbackDriver.restoreMedia()
        isMediaDucked.value = false
        modeStateMachine.dispatch(ModeEvent.SessionStopped)
        modeStateMachine.dispatch(ModeEvent.Error(message))
        lastError.value = message
        if (modeStateMachine.state.value.mode != ShellMode.SILENT) {
            feedbackDriver.playCue(AudioCue.ERROR)
        }
        hapticFeedback.trigger(HapticCue.ERROR)
        publishState()
        return Result.failure(error ?: IllegalStateException(message))
    }

    private suspend fun stopSessionLocked() {
        cancelLoopbackLocked()
        wakeDetector.stopListening()
        flushTtsPlayback()
        thinkingSummary.value = null
        if (transport?.connectionState?.value == ConnectionState.CONNECTED) {
            transport.sendEvent(ClientEvent.SessionStop(reason = "user"))
        }
        feedbackDriver.restoreMedia()
        isMediaDucked.value = false
        captureDriver.stopCapture()
        vadLevel.value = 0f
        modeStateMachine.dispatch(ModeEvent.SessionStopped)
        publishState()
    }

    private fun toWireMode(mode: ShellMode): String = when (mode) {
        ShellMode.IDLE_WAKE -> "command"
        ShellMode.PUSH_TO_TALK -> "push_to_talk"
        ShellMode.LIVE -> "live"
        ShellMode.SILENT -> "silent"
    }

    private fun buildSnapshot(modeState: ModeState = modeStateMachine.state.value): ShellState =
        ShellState(
            isServiceRunning = modeState.isActive,
            mode = modeState.mode,
            phase = modeState.phase,
            activeInput = captureDriver.activeInput.value,
            inputPreference = inputPreference.value,
            isCapturing = captureDriver.isCapturing.value,
            isMediaDucked = isMediaDucked.value,
            isLoopbackActive = isLoopbackActive.value,
            loopbackOnWake = loopbackOnWake.value,
            vadLevel = vadLevel.value,
            lastError = lastError.value,
            connectionState = transport?.connectionState?.value ?: ConnectionState.DISCONNECTED,
            serverUrl = serverUrl.value,
            voiceId = voiceId.value,
            thinkingSummary = thinkingSummary.value,
            transcripts = transcripts.value,
        )

    private fun publishState() {
        val next = buildSnapshot()
        if (_state.value != next) {
            _state.value = next
            onStateChanged(next)
        }
    }

    companion object {
        private const val DEFAULT_VOICE_ID = "assistant"
        private const val MAX_TRANSCRIPT_ENTRIES = 30
    }
}

/**
 * Android microphone foreground service keeping mic capture and wake detection alive
 * across lock-screen states, while exposing [VoiceServiceController] to bound clients.
 */
class VoiceForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun controller(): VoiceServiceController = orchestrator
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var notificationManager: NotificationManager
    private lateinit var orchestrator: VoiceSessionOrchestrator
    private var lastNotifiedState: ShellState? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureNotificationChannel()

        orchestrator = VoiceSessionOrchestrator(
            captureDriver = AndroidAudioCaptureDriver(applicationContext),
            feedbackDriver = AndroidAudioFeedbackDriver(applicationContext),
            wakeDetector = createDefaultWakeWordEngine(applicationContext),
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = PlatformHapticFeedback(applicationContext),
            transport = OkHttpVoiceTransport(),
            onStateChanged = { state ->
                if (state.isServiceRunning && shouldUpdateForegroundNotification(lastNotifiedState, state)) {
                    lastNotifiedState = state
                    runCatching { notificationManager.notify(NOTIFICATION_ID, buildNotification(state)) }
                } else if (!state.isServiceRunning) {
                    lastNotifiedState = null
                }
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    orchestrator.stopSession()
                    ServiceCompat.stopForeground(
                        this@VoiceForegroundService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    stopSelf()
                }
            }

            ACTION_TOGGLE_SILENT -> {
                startInForeground(orchestrator.state.value)
                val targetMode = if (orchestrator.state.value.mode == ShellMode.SILENT) {
                    ShellMode.IDLE_WAKE
                } else {
                    ShellMode.SILENT
                }
                serviceScope.launch {
                    orchestrator.setMode(targetMode)
                }
            }

            ACTION_MANUAL_WAKE -> {
                startInForeground(orchestrator.state.value)
                orchestrator.triggerManualWake()
            }

            ACTION_START, null -> {
                val modeName = intent?.getStringExtra(EXTRA_MODE)
                val mode = ShellMode.entries.firstOrNull { it.name == modeName } ?: ShellMode.IDLE_WAKE
                if (startInForeground(orchestrator.state.value.copy(mode = mode))) {
                    serviceScope.launch {
                        orchestrator.startSession(mode)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        orchestrator.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startInForeground(state: ShellState): Boolean = runCatching {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(state),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
    }.onFailure { error ->
        orchestrator.notifyError(error.message ?: "Unable to start microphone foreground service")
        stopSelf()
    }.isSuccess

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: ShellState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleSilentIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceForegroundService::class.java).setAction(ACTION_TOGGLE_SILENT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val toggleLabel = if (state.mode == ShellMode.SILENT) {
            getString(R.string.notification_action_wake)
        } else {
            getString(R.string.notification_action_silent)
        }
        val contentText = buildStatusText(state)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, toggleLabel, toggleSilentIntent)
            .addAction(0, getString(R.string.notification_action_stop), stopIntent)
            .build()
    }

    private fun buildStatusText(state: ShellState): String {
        val modeLabel = when (state.mode) {
            ShellMode.IDLE_WAKE -> "Wake listening"
            ShellMode.PUSH_TO_TALK -> "Push-to-talk"
            ShellMode.LIVE -> "Live conversation"
            ShellMode.SILENT -> "Silent mode"
        }
        val netLabel = when (state.connectionState) {
            ConnectionState.CONNECTED -> "online"
            ConnectionState.CONNECTING -> "connecting"
            ConnectionState.RECONNECTING -> "reconnecting"
            ConnectionState.DISCONNECTED -> "local"
        }
        val routeLabel = state.activeInput.label
        return "$modeLabel · ${state.phase.name.lowercase()} · $netLabel · $routeLabel"
    }

    companion object {
        const val CHANNEL_ID = "voice_shell_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.voice.shell.action.START"
        const val ACTION_STOP = "com.voice.shell.action.STOP"
        const val ACTION_TOGGLE_SILENT = "com.voice.shell.action.TOGGLE_SILENT"
        const val ACTION_MANUAL_WAKE = "com.voice.shell.action.MANUAL_WAKE"
        const val EXTRA_MODE = "extra_mode"

        fun start(context: Context, mode: ShellMode = ShellMode.IDLE_WAKE) {
            val intent = Intent(context, VoiceForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_MODE, mode.name)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, VoiceForegroundService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}

private class PlatformHapticFeedback(context: Context) : HapticFeedback {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Vibrator::class.java)
    }

    override fun trigger(cue: HapticCue) {
        val dev = vibrator ?: return
        if (!dev.hasVibrator()) return

        val effect = when (cue) {
            HapticCue.LISTENING -> VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE)
            HapticCue.CONFIRM_NEEDED -> VibrationEffect.createWaveform(longArrayOf(0L, 40L, 60L, 40L), -1)
            HapticCue.ERROR -> VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        runCatching { dev.vibrate(effect) }
    }
}
