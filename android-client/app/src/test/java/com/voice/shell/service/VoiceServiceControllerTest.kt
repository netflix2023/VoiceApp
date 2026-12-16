package com.voice.shell.service

import com.voice.shell.audio.AudioCaptureDriver
import com.voice.shell.audio.AudioCue
import com.voice.shell.audio.AudioFeedbackDriver
import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.audio.AudioInputRoute
import com.voice.shell.audio.AudioInputType
import com.voice.shell.audio.PcmAudioFormat
import com.voice.shell.network.ClientEvent
import com.voice.shell.network.ConnectionState
import com.voice.shell.network.ServerMessage
import com.voice.shell.network.VoiceTransport
import com.voice.shell.wake.ModeStateMachine
import com.voice.shell.wake.ShellMode
import com.voice.shell.wake.VoicePhase
import com.voice.shell.wake.WakeDetector
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test
    fun runEchoLoopbackRecordsFramesPlaysDoneAndSpeakingPcmThenRestoresIdleWake() = runTest {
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

        controller.setLoopbackOnWake(false)
        assertTrue(controller.startSession(ShellMode.IDLE_WAKE).isSuccess)
        testScheduler.runCurrent()

        val loopbackDeferred = async(dispatcher) { controller.runEchoLoopback(3_000L) }
        testScheduler.runCurrent()

        assertTrue(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertTrue(controller.state.value.isMediaDucked)
        assertFalse(wake.isListening.value)

        val frame1 = generateSineFrame(amplitude = 8_000, frequencyHz = 440.0)
        val frame2 = generateSineFrame(amplitude = 6_000, frequencyHz = 880.0)
        capture.emitFrame(frame1)
        capture.emitFrame(frame2)
        testScheduler.advanceTimeBy(3_001L)
        testScheduler.runCurrent()

        assertTrue(loopbackDeferred.await().isSuccess)
        assertFalse(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.isMediaDucked)
        assertTrue(wake.isListening.value)
        assertEquals(listOf(AudioCue.LISTENING, AudioCue.DONE), feedback.playedCues)
        assertEquals(1, feedback.playedPcmChunks.size)
        assertEquals(frame1.size + frame2.size, feedback.playedPcmChunks[0].size)

        controller.release()
    }

    @Test
    fun wakeDetectedWithLoopbackOnWakeEnabledRunsLockedScreenLoopbackFlow() = runTest {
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

        assertTrue(controller.state.value.loopbackOnWake)
        assertTrue(controller.startSession(ShellMode.IDLE_WAKE).isSuccess)
        testScheduler.runCurrent()

        controller.triggerManualWake()
        testScheduler.runCurrent()

        assertTrue(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertEquals(listOf(AudioCue.LISTENING), feedback.playedCues)
        assertEquals(listOf(HapticCue.LISTENING), haptics.triggered)

        val frame = generateSineFrame(amplitude = 9_000)
        capture.emitFrame(frame)
        testScheduler.advanceTimeBy(3_001L)
        testScheduler.runCurrent()

        assertFalse(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.isMediaDucked)
        assertTrue(wake.isListening.value)
        assertEquals(listOf(AudioCue.LISTENING, AudioCue.DONE), feedback.playedCues)
        assertEquals(1, feedback.playedPcmChunks.size)

        controller.release()
    }

    @Test
    fun triggerBargeInCancelsActiveLoopbackPlaybackAndKeepsListeningPhase() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver(suspendPcm = true)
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

        controller.setLoopbackOnWake(false)
        assertTrue(controller.startSession(ShellMode.IDLE_WAKE).isSuccess)
        testScheduler.runCurrent()

        val loopbackJob = launch(dispatcher) { controller.runEchoLoopback(3_000L) }
        testScheduler.runCurrent()

        capture.emitFrame(generateSineFrame(amplitude = 7_500))
        testScheduler.advanceTimeBy(3_001L)
        testScheduler.runCurrent()

        // Playback is now suspended inside SPEAKING phase.
        assertEquals(VoicePhase.SPEAKING, controller.state.value.phase)
        assertTrue(controller.state.value.isLoopbackActive)
        val stopCallsBeforeBargeIn = feedback.stopPlaybackCalls

        controller.triggerBargeIn()
        testScheduler.runCurrent()
        loopbackJob.join()

        assertEquals(stopCallsBeforeBargeIn + 1, feedback.stopPlaybackCalls)
        assertFalse(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertTrue(controller.state.value.isMediaDucked)

        controller.release()
    }

    @Test
    fun setPreferredInputUpdatesStateAndDelegatesToCaptureDriver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = FakeAudioFeedbackDriver(),
            wakeDetector = FakeWakeDetector(),
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            dispatcher = dispatcher,
        )

        controller.setPreferredInput(AudioInputPreference.BLUETOOTH_ONLY)
        assertEquals(AudioInputPreference.BLUETOOTH_ONLY, controller.state.value.inputPreference)
        assertEquals(AudioInputPreference.BLUETOOTH_ONLY, capture.lastPreferredInput)

        controller.release()
    }

    @Test
    fun notificationFilterSkipsPureVadLevelChangesAndFiresOnRouteOrPhaseChange() {
        val base = ShellState(
            isServiceRunning = true,
            mode = ShellMode.IDLE_WAKE,
            phase = VoicePhase.IDLE,
            activeInput = AudioInputRoute(AudioInputType.BLUETOOTH_SCO, "Galaxy Buds", isBluetoothActive = true),
            vadLevel = 0.10f,
        )
        assertTrue(shouldUpdateForegroundNotification(null, base))
        assertFalse(shouldUpdateForegroundNotification(base, base.copy(vadLevel = 0.65f)))
        assertTrue(shouldUpdateForegroundNotification(base, base.copy(phase = VoicePhase.LISTENING)))
        assertTrue(shouldUpdateForegroundNotification(base, base.copy(mode = ShellMode.SILENT)))
        assertTrue(
            shouldUpdateForegroundNotification(
                base,
                base.copy(activeInput = AudioInputRoute(AudioInputType.BUILTIN_MIC, "Phone Mic", false)),
            ),
        )
        assertTrue(shouldUpdateForegroundNotification(base, base.copy(connectionState = ConnectionState.CONNECTED)))
    }

    @Test
    fun connectServerDisablesLoopbackOnWakeAndGatesIdleWakeUntilTrigger() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver()
        val wake = FakeWakeDetector()
        val transport = FakeVoiceTransport()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            transport = transport,
            dispatcher = dispatcher,
        )

        assertTrue(controller.state.value.loopbackOnWake)
        controller.connectServer("wss://modal.example/ws/voice", authToken = "tok-1")
        testScheduler.runCurrent()

        assertEquals("wss://modal.example/ws/voice", controller.state.value.serverUrl)
        assertEquals("wss://modal.example/ws/voice", transport.lastConnectedUrl)
        assertEquals("tok-1", transport.lastAuthToken)
        assertEquals(ConnectionState.CONNECTED, controller.state.value.connectionState)
        assertFalse(controller.state.value.loopbackOnWake)

        assertTrue(controller.startSession(ShellMode.IDLE_WAKE).isSuccess)
        testScheduler.runCurrent()

        // While waiting for wake word in IDLE_WAKE, frames feed wake detector only — zero audio hits network.
        val idleFrame = generateSineFrame(amplitude = 8_000)
        capture.emitFrame(idleFrame)
        testScheduler.runCurrent()
        assertEquals(1, wake.processedFrames.size)
        assertTrue(transport.sentAudioFrames.isEmpty())
        assertTrue(transport.sentEvents.isEmpty())

        // Wake fires -> sends SessionStart("command"), stays out of echo loopback, streams active PCM.
        wake.triggerWake()
        testScheduler.runCurrent()
        assertFalse(controller.state.value.isLoopbackActive)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertEquals(listOf(ClientEvent.SessionStart(mode = "command", voiceId = "assistant")), transport.sentEvents)

        val liveFrame = generateSineFrame(amplitude = 10_000)
        capture.emitFrame(liveFrame)
        testScheduler.runCurrent()
        assertEquals(1, transport.sentAudioFrames.size)
        assertTrue(liveFrame.contentEquals(transport.sentAudioFrames[0]))

        controller.release()
    }

    @Test
    fun sequentialTtsQueuePlaysChunksAndFlushesImmediatelyOnAudioStopAndBargeIn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver(suspendPcm = true)
        val wake = FakeWakeDetector()
        val transport = FakeVoiceTransport()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            transport = transport,
            dispatcher = dispatcher,
        )

        controller.connectServer("wss://modal.example/ws/voice")
        assertTrue(controller.startSession(ShellMode.LIVE).isSuccess)
        testScheduler.runCurrent()

        val chunk1 = generateSineFrame(amplitude = 3_000)
        val chunk2 = generateSineFrame(amplitude = 4_000)
        val chunk3 = generateSineFrame(amplitude = 5_000)
        transport.emitIncoming(ServerMessage.StateChanged("speaking"))
        transport.emitIncoming(ServerMessage.ThinkingStatus("Recalled 2 memories"))
        transport.emitIncoming(ServerMessage.AudioChunk(chunk1))
        transport.emitIncoming(ServerMessage.AudioChunk(chunk2))
        transport.emitIncoming(ServerMessage.AudioChunk(chunk3))
        testScheduler.runCurrent()

        assertEquals(VoicePhase.SPEAKING, controller.state.value.phase)
        assertEquals("Recalled 2 memories", controller.state.value.thinkingSummary)
        // Complete chunk1 only -> chunk2 begins playing and suspends cleanly on gate.
        assertTrue(feedback.completeNextSuspendedPcm())
        testScheduler.runCurrent()
        assertEquals(1, feedback.playedPcmChunks.size)
        assertTrue(chunk1.contentEquals(feedback.playedPcmChunks[0]))

        // Server AudioStop flushes active chunk2 + queued chunk3 immediately without playing them.
        val stopsBefore = feedback.stopPlaybackCalls
        transport.emitIncoming(ServerMessage.AudioStop("barge_in"))
        testScheduler.runCurrent()
        assertEquals(stopsBefore + 1, feedback.stopPlaybackCalls)
        assertNull(controller.state.value.thinkingSummary)
        assertEquals(1, feedback.playedPcmChunks.size)

        // UI triggerBargeIn flushes a second TTS burst and emits ClientEvent.BargeIn("ui").
        transport.emitIncoming(ServerMessage.StateChanged("speaking"))
        transport.emitIncoming(ServerMessage.AudioChunk(chunk2))
        transport.emitIncoming(ServerMessage.AudioChunk(chunk3))
        testScheduler.runCurrent()
        controller.triggerBargeIn()
        testScheduler.runCurrent()
        assertEquals(stopsBefore + 2, feedback.stopPlaybackCalls)
        assertEquals(VoicePhase.LISTENING, controller.state.value.phase)
        assertTrue(transport.sentEvents.any { it == ClientEvent.BargeIn(source = "ui") })
        assertEquals(1, feedback.playedPcmChunks.size)

        controller.release()
    }

    @Test
    fun serverStateIdleAfterSpeakingDrainsQueuedPcmBeforeRearmingIdleWake() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver(suspendPcm = true)
        val wake = FakeWakeDetector()
        val transport = FakeVoiceTransport()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = wake,
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            transport = transport,
            dispatcher = dispatcher,
        )

        controller.connectServer("wss://modal.example/ws/voice")
        assertTrue(controller.startSession(ShellMode.IDLE_WAKE).isSuccess)
        testScheduler.runCurrent()
        wake.triggerWake()
        testScheduler.runCurrent()

        val ttsChunk = generateSineFrame(amplitude = 6_000)
        transport.emitIncoming(ServerMessage.StateChanged("speaking"))
        transport.emitIncoming(ServerMessage.AudioChunk(ttsChunk))
        transport.emitIncoming(ServerMessage.StateChanged("idle"))
        testScheduler.runCurrent()

        // Wake detector must stay disarmed and media ducked until buffered TTS finishes playing.
        assertFalse(wake.isListening.value)
        assertTrue(controller.state.value.isMediaDucked)
        assertTrue(feedback.playedPcmChunks.isEmpty())

        assertTrue(feedback.completeNextSuspendedPcm())
        testScheduler.runCurrent()

        assertEquals(1, feedback.playedPcmChunks.size)
        assertEquals(VoicePhase.IDLE, controller.state.value.phase)
        assertFalse(controller.state.value.isMediaDucked)
        assertTrue(wake.isListening.value)

        controller.release()
    }

    @Test
    fun pushToTalkAndSetVoiceEmitCanonicalBridgeControlEvents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val transport = FakeVoiceTransport()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = FakeAudioFeedbackDriver(),
            wakeDetector = FakeWakeDetector(),
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            transport = transport,
            dispatcher = dispatcher,
        )

        controller.connectServer("wss://modal.example/ws/voice")
        assertTrue(controller.startSession(ShellMode.PUSH_TO_TALK).isSuccess)
        testScheduler.runCurrent()

        controller.setVoice("coach")
        testScheduler.runCurrent()
        assertEquals("coach", controller.state.value.voiceId)
        assertTrue(transport.sentEvents.contains(ClientEvent.VoiceSet("coach")))

        controller.setPushToTalk(true)
        testScheduler.runCurrent()
        assertTrue(transport.sentEvents.contains(ClientEvent.SessionStart(mode = "push_to_talk", voiceId = "coach")))

        val pttFrame = generateSineFrame(amplitude = 9_500)
        capture.emitFrame(pttFrame)
        testScheduler.runCurrent()
        assertEquals(1, transport.sentAudioFrames.size)

        controller.setPushToTalk(false)
        testScheduler.runCurrent()
        assertTrue(transport.sentEvents.contains(ClientEvent.EndOfUtterance()))

        controller.disconnectServer()
        testScheduler.runCurrent()
        assertTrue(transport.sentEvents.any { it is ClientEvent.SessionStop })
        assertEquals(ConnectionState.DISCONNECTED, controller.state.value.connectionState)

        controller.release()
        assertEquals(1, transport.releaseCalls)
    }

    @Test
    fun silentModeSuppressesTtsSupportsTextInputAndCapsRollingTranscripts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val capture = FakeAudioCaptureDriver()
        val feedback = FakeAudioFeedbackDriver()
        val transport = FakeVoiceTransport()
        val controller = VoiceSessionOrchestrator(
            captureDriver = capture,
            feedbackDriver = feedback,
            wakeDetector = FakeWakeDetector(),
            modeStateMachine = ModeStateMachine(),
            hapticFeedback = RecordingHaptics(),
            transport = transport,
            dispatcher = dispatcher,
        )

        controller.connectServer("wss://modal.example/ws/voice")
        assertTrue(controller.startSession(ShellMode.SILENT).isSuccess)
        testScheduler.runCurrent()
        assertTrue(transport.sentEvents.contains(ClientEvent.SessionStart(mode = "silent", voiceId = "assistant")))

        assertFalse(controller.sendTextInput("   "))
        assertTrue(controller.sendTextInput("  Check build status  "))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.THINKING, controller.state.value.phase)
        assertTrue(transport.sentEvents.contains(ClientEvent.TextInput("Check build status")))

        // TTS PCM audio chunks and earcons stay suppressed in SILENT mode.
        transport.emitIncoming(ServerMessage.AudioChunk(generateSineFrame(amplitude = 5_000)))
        transport.emitIncoming(ServerMessage.CuePlay("done"))
        testScheduler.runCurrent()
        assertTrue(feedback.playedPcmChunks.isEmpty())
        assertTrue(feedback.playedCues.isEmpty())

        // Partial transcripts update in place for same role; final replaces trailing partial; list caps at 30.
        transport.emitIncoming(ServerMessage.Transcript(role = "assistant", text = "He", isFinal = false))
        transport.emitIncoming(ServerMessage.Transcript(role = "assistant", text = "Hello", isFinal = false))
        testScheduler.runCurrent()
        assertEquals(listOf(TranscriptEntry("assistant", "Hello", isFinal = false)), controller.state.value.transcripts)

        transport.emitIncoming(ServerMessage.Transcript(role = "assistant", text = "Hello world!", isFinal = true))
        testScheduler.runCurrent()
        assertEquals(listOf(TranscriptEntry("assistant", "Hello world!", isFinal = true)), controller.state.value.transcripts)

        for (i in 1..35) {
            transport.emitIncoming(ServerMessage.Transcript(role = "user", text = "msg-$i", isFinal = true))
        }
        testScheduler.runCurrent()
        val transcripts = controller.state.value.transcripts
        assertEquals(30, transcripts.size)
        assertEquals("msg-6", transcripts.first().text)
        assertEquals("msg-35", transcripts.last().text)

        controller.release()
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
        var lastPreferredInput: AudioInputPreference? = null
            private set

        override suspend fun startCapture(): Result<Unit> {
            startFailure?.let { return Result.failure(it) }
            _isCapturing.value = true
            return Result.success(Unit)
        }

        override suspend fun stopCapture() {
            _isCapturing.value = false
        }

        override fun setPreferredInput(preference: AudioInputPreference) {
            lastPreferredInput = preference
        }

        override fun release() {
            releaseCalls += 1
            _isCapturing.value = false
        }

        suspend fun emitFrame(frame: ByteArray) {
            _pcmFrames.emit(frame)
        }
    }

    private class FakeAudioFeedbackDriver(
        private val suspendPcm: Boolean = false,
    ) : AudioFeedbackDriver {
        val playedCues = mutableListOf<AudioCue>()
        val playedPcmChunks = mutableListOf<ByteArray>()
        var stopPlaybackCalls = 0
            private set
        var releaseCalls = 0
            private set
        private var ducked = false
        private var playbackGate: CompletableDeferred<Unit>? = null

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

        override suspend fun playPcm(pcm: ByteArray) {
            if (suspendPcm) {
                val gate = CompletableDeferred<Unit>().also { playbackGate = it }
                gate.await()
            }
            playedPcmChunks += pcm
        }

        override fun stopPlayback() {
            stopPlaybackCalls += 1
            playbackGate?.complete(Unit)
            playbackGate = null
        }

        override fun release() {
            releaseCalls += 1
            ducked = false
            playbackGate?.complete(Unit)
            playbackGate = null
        }

        fun finishCurrentPcm(): Boolean = completeNextSuspendedPcm()

        fun completeNextSuspendedPcm(): Boolean {
            val gate = playbackGate ?: return false
            playbackGate = null
            gate.complete(Unit)
            return true
        }
    }

    private class FakeVoiceTransport : VoiceTransport {
        private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
        override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

        private val _incoming = MutableSharedFlow<ServerMessage>(extraBufferCapacity = 64)
        override val incoming: Flow<ServerMessage> = _incoming.asSharedFlow()

        var lastConnectedUrl: String? = null
            private set
        var lastAuthToken: String? = null
            private set
        val sentAudioFrames = mutableListOf<ByteArray>()
        val sentEvents = mutableListOf<ClientEvent>()
        var releaseCalls = 0
            private set

        override fun connect(serverUrl: String, authToken: String?) {
            lastConnectedUrl = serverUrl
            lastAuthToken = authToken
            _connectionState.value = ConnectionState.CONNECTED
        }

        override fun disconnect() {
            _connectionState.value = ConnectionState.DISCONNECTED
        }

        override fun sendAudio(pcmFrame: ByteArray): Boolean {
            if (_connectionState.value != ConnectionState.CONNECTED) return false
            sentAudioFrames += pcmFrame
            return true
        }

        override fun sendEvent(event: ClientEvent): Boolean {
            if (_connectionState.value != ConnectionState.CONNECTED) return false
            sentEvents += event
            return true
        }

        override fun release() {
            releaseCalls += 1
            _connectionState.value = ConnectionState.DISCONNECTED
        }

        suspend fun emitIncoming(message: ServerMessage) {
            _incoming.emit(message)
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
