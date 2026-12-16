package com.voice.shell.service

import com.voice.shell.audio.AudioCaptureDriver
import com.voice.shell.audio.AudioCue
import com.voice.shell.audio.AudioFeedbackDriver
import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.audio.AudioInputRoute
import com.voice.shell.audio.AudioInputType
import com.voice.shell.audio.PcmAudioFormat
import com.voice.shell.wake.ModeStateMachine
import com.voice.shell.wake.ShellMode
import com.voice.shell.wake.VoicePhase
import com.voice.shell.wake.WakeDetector
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceServiceControllerTest {

    @Test
    fun startSessionIdleWakeKeepsCaptureActiveWithoutDuckingUntilWakeFires() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver(
            route = AudioInputRoute(AudioInputType.BLUETOOTH_BLE, "Galaxy Buds", isBluetoothActive = true),
        )
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val haptics = RecordingHaptics()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = haptics,
            dispatcher = dispatcher,
        )

        val result = controller.startSession(ShellMode.IDLE_WAKE)
        testScheduler.runCurrent()

        assertTrue(result.isSuccess)
        val state = controller.state.value
        assertTrue(state.isServiceRunning)
        assertEquals(ShellMode.IDLE_WAKE, state.mode)
        assertEquals(VoicePhase.IDLE, state.phase)
        assertTrue(state.isCapturing)
        assertEquals(AudioInputType.BLUETOOTH_BLE, state.activeInput.type)
        assertTrue(wake.isListening.value)
        assertFalse(state.isMediaDucked)
        assertTrue(feedback.playedCues.isEmpty())
        assertTrue(haptics.triggered.isEmpty())

        // Incoming 16 kHz PCM frames feed wake detector and update VAD level.
        val speechFrame = generateSineFrame(amplitude = 10_000)
        capture.emitFrame(speechFrame)
        testScheduler.runCurrent()

        assertEquals(1, wake.processedFrames.size)
        assertTrue(controller.state.value.vadLevel > 0.1f)

        // Wake fires -> duck media, play listening cue + haptic, pause wake detector for turn.
        wake.triggerWake()
        testScheduler.runCurrent()

        val activeState = controller.state.value
        assertEquals(VoicePhase.LISTENING, activeState.phase)
        assertTrue(activeState.isMediaDucked)
        assertFalse(wake.isListening.value)
        assertEquals(listOf(AudioCue.LISTENING), feedback.playedCues)
        assertEquals(listOf(HapticCue.LISTENING), haptics.triggered)

        controller.release()
    }

    @Test
    fun triggerBargeInFlushesPlaybackImmediatelyAndEntersListening() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val haptics = RecordingHaptics()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = haptics,
            dispatcher = dispatcher,
        )

        assertTrue(controller.startSession(ShellMode.LIVE).isSuccess)
        testScheduler.runCurrent()

        controller.notifyPhase(VoicePhase.SPEAKING)
        assertEquals(VoicePhase.SPEAKING, controller.state.value.phase)
        feedback.playedCues.clear()
        haptics.triggered.clear()

        controller.triggerBargeIn()

        assertEquals(1, feedback.stopPlaybackCalls)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertEquals(listOf(AudioCue.LISTENING), feedback.playedCues)
        assertEquals(listOf(HapticCue.LISTENING), haptics.triggered)

        controller.release()
    }

    @Test
    fun silentModeSuppressesListeningCueAndHapticButPreservesConfirmAndErrorHaptics() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val haptics = RecordingHaptics()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = haptics,
            dispatcher = dispatcher,
        )

        assertTrue(controller.startSession(ShellMode.LIVE).isSuccess)
        testScheduler.runCurrent()
        assertTrue(controller.state.value.isMediaDucked)
        feedback.playedCues.clear()
        haptics.triggered.clear()

        controller.setMode(ShellMode.SILENT)
        testScheduler.runCurrent()

        val silentState = controller.state.value
        assertEquals(ShellMode.SILENT, silentState.mode)
        assertEquals(VoicePhase.IDLE, silentState.phase)
        assertFalse(silentState.isCapturing)
        assertFalse(silentState.isMediaDucked)
        assertFalse(wake.isListening.value)

        // Even if listening/thinking occur, SILENT mode suppresses LISTENING audio & haptic.
        controller.notifyPhase(VoicePhase.LISTENING)
        assertTrue(feedback.playedCues.isEmpty())
        assertTrue(haptics.triggered.isEmpty())

        // Safety confirmation and errors still trigger haptics in SILENT mode without spoken audio cues.
        controller.notifyPhase(VoicePhase.CONFIRM_NEEDED)
        controller.notifyError("Host unreachable")
        assertEquals(listOf(HapticCue.CONFIRM_NEEDED, HapticCue.ERROR), haptics.triggered)
        assertTrue(feedback.playedCues.isEmpty())
        assertEquals("Host unreachable", controller.state.value.lastError)

        controller.release()
    }

    @Test
    fun pushToTalkCapturesOnlyWhilePressedAndRestoresMediaAfterTurn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val haptics = RecordingHaptics()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = haptics,
            dispatcher = dispatcher,
        )

        assertTrue(controller.startSession(ShellMode.PUSH_TO_TALK).isSuccess)
        testScheduler.runCurrent()
        assertFalse(controller.state.value.isCapturing)
        assertFalse(controller.state.value.isMediaDucked)

        controller.setPushToTalk(true)
        testScheduler.runCurrent()
        assertTrue(controller.state.value.isCapturing)
        assertTrue(controller.state.value.isMediaDucked)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertEquals(listOf(AudioCue.LISTENING), feedback.playedCues)

        controller.setPushToTalk(false)
        testScheduler.runCurrent()
        assertFalse(controller.state.value.isCapturing)
        assertEquals(VoicePhase.THINKING, controller.state.value.phase)

        controller.notifyTurnCompleted()
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.isMediaDucked)

        controller.release()
    }

    @Test
    fun startSessionFailureReportsErrorAndStopReleaseCleanUpIdempotently() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val failingCapture = FakeAudioCaptureDriver(
            startFailure = SecurityException("RECORD_AUDIO denied"),
        )
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val haptics = RecordingHaptics()
        val failingController = VoiceSessionOrchestrator(
            captureDriver = failingCapture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = haptics,
            dispatcher = dispatcher,
        )

        val failResult = failingController.startSession(ShellMode.IDLE_WAKE)
        assertTrue(failResult.isFailure)
        assertFalse(failingController.state.value.isServiceRunning)
        assertEquals(VoicePhase.ERROR, failingController.state.value.phase)
        assertEquals("RECORD_AUDIO denied", failingController.state.value.lastError)
        assertEquals(listOf(AudioCue.ERROR), feedback.playedCues)
        assertEquals(listOf(HapticCue.ERROR), haptics.triggered)
        failingController.release()

        val workingCapture = FakeAudioCaptureDriver()
        val workingFeedback = FakeAudioFeedbackDriver()
        val workingWake = FakeWakeDetector()
        val workingController = VoiceSessionOrchestrator(
            captureDriver = workingCapture,
            feedbackDriver = workingFeedback,
            wakeDetector = workingWake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            dispatcher = dispatcher,
        )
        assertTrue(workingController.startSession(ShellMode.LIVE).isSuccess)
        testScheduler.runCurrent()
        assertNull(workingController.state.value.lastError)

        workingController.stopSession()
        testScheduler.runCurrent()
        assertFalse(workingController.state.value.isServiceRunning)
        assertFalse(workingController.state.value.isCapturing)
        assertFalse(workingController.state.value.isMediaDucked)
        assertEquals(0f, workingController.state.value.vadLevel)

        workingController.release()
        workingController.release()
        assertEquals(1, workingCapture.releaseCalls)
        assertEquals(1, workingFeedback.releaseCalls)
        assertEquals(1, workingWake.releaseCalls)
    }

    private fun generateSineFrame(amplitude: Int, frequencyHz: Double = 440.0): ByteArray {
        val bytes = ByteArray(PcmAudioFormat.FRAME_BYTES)
        for (i in 0 until PcmAudioFormat.FRAME_SAMPLES) {
            val angle = 2.0 * PI * frequencyHz * i / PcmAudioFormat.SAMPLE_RATE_HZ
            val sample = (sin(angle) * amplitude).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val idx = i * PcmAudioFormat.BYTES_PER_SAMPLE
            bytes[idx] = (sample and 0xFF).toByte()
            bytes[idx + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private class FakeAudioCaptureDriver(
        route: AudioInputRoute = AudioInputRoute(AudioInputType.BUILTIN_MIC, "Phone Mic", false),
        private val startFailure: Throwable? = null,
    ) : AudioCaptureDriver {
        private val _pcmFrames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        override val pcmFrames: Flow<ByteArray> = _pcmFrames.asSharedFlow()

        private val _activeInput = MutableStateFlow(route)
        override val activeInput: StateFlow<AudioInputRoute> = _activeInput.asStateFlow()

        private val _isCapturing = MutableStateFlow(false)
        override val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        var releaseCalls = 0
            private set

        override suspend fun startCapture(): Result<Unit> {
            startFailure?.let { return Result.failure(it) }
            _isCapturing.value = true
            return Result.success(Unit)
        }

        override suspend fun stopCapture() {
            _isCapturing.value = false
        }

        override fun setPreferredInput(preference: AudioInputPreference) = Unit

        override fun release() {
            releaseCalls += 1
            _isCapturing.value = false
        }

        suspend fun emitFrame(frame: ByteArray) {
            _pcmFrames.emit(frame)
        }
    }

    private class FakeAudioFeedbackDriver : AudioFeedbackDriver {
        val playedCues = mutableListOf<AudioCue>()
        var stopPlaybackCalls = 0
            private set
        var releaseCalls = 0
            private set
        private var ducked = false

        override fun playCue(cue: AudioCue) {
            playedCues += cue
        }

        override fun duckMedia(): Boolean {
            ducked = true
            return true
        }

        override fun restoreMedia() {
            ducked = false
        }

        override suspend fun playPcm(pcm: ByteArray) = Unit

        override fun stopPlayback() {
            stopPlaybackCalls += 1
        }

        override fun release() {
            releaseCalls += 1
            ducked = false
        }
    }

    private class FakeWakeDetector : WakeDetector {
        private val _onWakeDetected = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val onWakeDetected: SharedFlow<Unit> = _onWakeDetected.asSharedFlow()

        private val _isListening = MutableStateFlow(false)
        override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

        val processedFrames = mutableListOf<ByteArray>()
        var releaseCalls = 0
            private set

        override fun startListening() {
            _isListening.value = true
        }

        override fun stopListening() {
            _isListening.value = false
        }

        override fun processFrame(pcmFrame: ByteArray) {
            if (_isListening.value) {
                processedFrames += pcmFrame
            }
        }

        override fun release() {
            releaseCalls += 1
            _isListening.value = false
        }

        fun triggerWake() {
            _onWakeDetected.tryEmit(Unit)
        }
    }

    private class RecordingHaptics : HapticFeedback {
        val triggered = mutableListOf<HapticCue>()

        override fun trigger(cue: HapticCue) {
            triggered += cue
        }
    }
}
