package com.voice.shell.wake

import com.voice.shell.audio.PcmAudioFormat
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeAndModeTests {

    @Test
    fun modeStateMachineHandlesIdleWakeTurnLifecycle() {
        val machine = ModeStateMachine()
        assertEquals(ModeState(isActive = false, mode = ShellMode.IDLE_WAKE, phase = VoicePhase.IDLE), machine.state.value)

        val started = machine.dispatch(ModeEvent.SessionStarted)
        assertTrue(started.isActive)
        assertEquals(ShellMode.IDLE_WAKE, started.mode)
        assertEquals(VoicePhase.IDLE, started.phase)

        val listening = machine.dispatch(ModeEvent.WakeDetected)
        assertEquals(VoicePhase.LISTENING, listening.phase)

        assertEquals(VoicePhase.THINKING, machine.dispatch(ModeEvent.PhaseChanged(VoicePhase.THINKING)).phase)
        assertEquals(VoicePhase.SPEAKING, machine.dispatch(ModeEvent.PhaseChanged(VoicePhase.SPEAKING)).phase)

        val completed = machine.dispatch(ModeEvent.TurnCompleted)
        assertEquals(ShellMode.IDLE_WAKE, completed.mode)
        assertEquals(VoicePhase.IDLE, completed.phase)
    }

    @Test
    fun modeStateMachineHandlesLiveModeContinuousLoopAndBargeIn() {
        val machine = ModeStateMachine()
        machine.dispatch(ModeEvent.SetMode(ShellMode.LIVE))
        val started = machine.dispatch(ModeEvent.SessionStarted)
        assertEquals(ShellMode.LIVE, started.mode)
        assertEquals(VoicePhase.LISTENING, started.phase)

        machine.dispatch(ModeEvent.PhaseChanged(VoicePhase.SPEAKING))
        val bargedIn = machine.dispatch(ModeEvent.BargeIn)
        assertEquals(VoicePhase.LISTENING, bargedIn.phase)

        machine.dispatch(ModeEvent.PhaseChanged(VoicePhase.SPEAKING))
        val completed = machine.dispatch(ModeEvent.TurnCompleted)
        assertEquals(VoicePhase.LISTENING, completed.phase)
    }

    @Test
    fun modeStateMachineHandlesPushToTalkAndSilentSuppressionRules() {
        val machine = ModeStateMachine()
        machine.dispatch(ModeEvent.SessionStarted)

        val pttIdle = machine.dispatch(ModeEvent.SetMode(ShellMode.PUSH_TO_TALK))
        assertEquals(ShellMode.PUSH_TO_TALK, pttIdle.mode)
        assertEquals(VoicePhase.IDLE, pttIdle.phase)

        assertEquals(VoicePhase.LISTENING, machine.dispatch(ModeEvent.PushToTalkChanged(true)).phase)
        assertEquals(VoicePhase.THINKING, machine.dispatch(ModeEvent.PushToTalkChanged(false)).phase)
        assertEquals(VoicePhase.IDLE, machine.dispatch(ModeEvent.TurnCompleted).phase)

        val silent = machine.dispatch(ModeEvent.SetMode(ShellMode.SILENT))
        assertEquals(ShellMode.SILENT, silent.mode)
        assertEquals(VoicePhase.IDLE, silent.phase)

        // Wake and barge-in must not enter spoken listening inside SILENT mode.
        assertEquals(VoicePhase.IDLE, machine.dispatch(ModeEvent.WakeDetected).phase)
        assertEquals(VoicePhase.IDLE, machine.dispatch(ModeEvent.BargeIn).phase)

        assertEquals(VoicePhase.ERROR, machine.dispatch(ModeEvent.Error("Connection lost")).phase)
        val stopped = machine.dispatch(ModeEvent.SessionStopped)
        assertFalse(stopped.isActive)
        assertEquals(VoicePhase.IDLE, stopped.phase)
    }

    @Test
    fun wakeWordEngineDetectsSustainedSpeechOnsetAndEnforcesCooldown() = runTest {
        val engine = WakeWordEngine(
            scorer = EnergyOnsetWakeScorer(
                rmsThreshold = 0.08f,
                requiredActiveFrames = 3,
                cooldownFrames = 5,
            ),
        )
        val speechFrame = generateSineFrame(amplitude = 9_000) // normalized RMS ~0.194
        val quietFrame = generateSineFrame(amplitude = 300)    // normalized RMS ~0.006

        val detections = async { engine.onWakeDetected.take(2).toList() }
        testScheduler.runCurrent()

        // Frames while disarmed must be ignored.
        repeat(4) { engine.processFrame(speechFrame) }
        assertFalse(engine.isListening.value)

        engine.startListening()
        assertTrue(engine.isListening.value)

        // Quiet noise resets onset count; 2 loud frames aren't enough yet; 3rd triggers.
        engine.processFrame(speechFrame)
        engine.processFrame(speechFrame)
        engine.processFrame(quietFrame)
        engine.processFrame(speechFrame)
        engine.processFrame(speechFrame)
        engine.processFrame(speechFrame) // Wake #1

        // Frames during cooldown (5 frames) must not re-trigger immediately.
        repeat(5) { engine.processFrame(speechFrame) }

        // Next 3 sustained frames after cooldown trigger Wake #2.
        repeat(3) { engine.processFrame(speechFrame) }

        assertEquals(2, detections.await().size)
    }

    @Test
    fun wakeWordEngineIgnoresMalformedFramesAndRespectsStopAndRelease() {
        var scorerInvocations = 0
        val engine = WakeWordEngine(
            scorer = WakeFrameScorer {
                scorerInvocations += 1
                true
            },
        )

        engine.startListening()
        engine.processFrame(ByteArray(0))
        engine.processFrame(ByteArray(1))
        assertEquals(0, scorerInvocations)

        engine.stopListening()
        assertFalse(engine.isListening.value)
        engine.processFrame(generateSineFrame(amplitude = 5_000))
        assertEquals(0, scorerInvocations)

        engine.release()
        engine.startListening()
        assertFalse(engine.isListening.value)
        engine.processFrame(generateSineFrame(amplitude = 5_000))
        assertEquals(0, scorerInvocations)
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
}
