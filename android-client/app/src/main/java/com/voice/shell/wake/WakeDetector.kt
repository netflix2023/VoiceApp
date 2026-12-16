package com.voice.shell.wake

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Deep-module contract for offline wake-word detection over 16 kHz mono 32 ms PCM frames.
 * Fed from the single active [com.voice.shell.audio.AudioCaptureDriver] stream to prevent
 * competing AudioRecord instances on Android 14–16.
 */
interface WakeDetector {
    /** Emits once each time the wake trigger fires while listening is armed. */
    val onWakeDetected: SharedFlow<Unit>

    /** Whether wake detection is currently armed. */
    val isListening: StateFlow<Boolean>

    fun startListening()
    fun stopListening()

    /** Evaluates one 32 ms / 1,024-byte PCM frame when armed; no-op otherwise. */
    fun processFrame(pcmFrame: ByteArray)

    fun release()
}
