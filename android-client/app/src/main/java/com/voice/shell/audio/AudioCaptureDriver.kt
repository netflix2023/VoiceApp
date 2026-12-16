package com.voice.shell.audio

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Canonical PCM format matching `shared/protocol.md` (`DEC-003`):
 * 16 kHz, signed 16-bit little-endian, mono, 32 ms (512 samples / 1,024 bytes) per frame.
 */
object PcmAudioFormat {
    const val SAMPLE_RATE_HZ: Int = 16_000
    const val CHANNEL_COUNT: Int = 1
    const val BITS_PER_SAMPLE: Int = 16
    const val BYTES_PER_SAMPLE: Int = BITS_PER_SAMPLE / 8
    const val FRAME_DURATION_MS: Int = 32
    const val FRAME_SAMPLES: Int = (SAMPLE_RATE_HZ * FRAME_DURATION_MS) / 1000
    const val FRAME_BYTES: Int = FRAME_SAMPLES * CHANNEL_COUNT * BYTES_PER_SAMPLE
}

/**
 * Preference controlling which microphone route [AudioCaptureDriver] selects.
 */
enum class AudioInputPreference {
    /** Prefer connected Bluetooth SCO/BLE earbuds, falling back to the built-in mic. */
    AUTO,

    /** Require an active Bluetooth SCO or BLE Audio input route. */
    BLUETOOTH_ONLY,

    /** Force the device's built-in microphone even when Bluetooth audio is connected. */
    BUILTIN_MIC,
}

/**
 * Physical microphone route currently active for capture.
 */
enum class AudioInputType {
    UNKNOWN,
    BUILTIN_MIC,
    BLUETOOTH_SCO,
    BLUETOOTH_BLE,
    WIRED_HEADSET,
}

/**
 * Observable capture route metadata exposed without leaking Android SDK device types.
 */
data class AudioInputRoute(
    val type: AudioInputType = AudioInputType.UNKNOWN,
    val label: String = "Default",
    val isBluetoothActive: Boolean = false,
)

/**
 * Deep-module contract owning microphone capture, hardware DSP (AEC/NS/AGC),
 * and Bluetooth SCO/BLE input routing behind a concise public surface.
 */
interface AudioCaptureDriver {
    /** Hot stream of fixed-size (`PcmAudioFormat.FRAME_BYTES`) 16 kHz mono PCM frames. */
    val pcmFrames: Flow<ByteArray>

    /** Currently active microphone input route. */
    val activeInput: StateFlow<AudioInputRoute>

    /** Whether microphone capture is currently running. */
    val isCapturing: StateFlow<Boolean>

    /**
     * Configures audio routing and starts capturing 32 ms PCM frames.
     * Idempotent if already capturing; returns failure when permissions or hardware init fail.
     */
    suspend fun startCapture(): Result<Unit>

    /**
     * Stops microphone capture and tears down transient SCO/capture state cleanly.
     * Safe to invoke when already stopped.
     */
    suspend fun stopCapture()

    /**
     * Updates the preferred microphone route (applied immediately or on next [startCapture]).
     */
    fun setPreferredInput(preference: AudioInputPreference)

    /**
     * Releases all audio hardware/routing resources; idempotent and leaves [isCapturing] false.
     */
    fun release()
}
