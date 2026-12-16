package com.voice.shell.wake

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pluggable frame scorer allowing dependency-free onset detection now and drop-in
 * Porcupine or openWakeWord inference later without touching [VoiceForegroundService].
 */
fun interface WakeFrameScorer {
    fun acceptsFrame(pcmFrame: ByteArray): Boolean
    fun reset() {}
}

/**
 * Computes normalized [0.0, 1.0] RMS energy from signed 16-bit little-endian PCM bytes.
 */
internal fun calculateNormalizedRms(pcmFrame: ByteArray): Float {
    val alignedBytes = pcmFrame.size and 1.inv()
    if (alignedBytes == 0) return 0f

    val sampleCount = alignedBytes / 2
    var sumSquares = 0.0
    var i = 0
    while (i < alignedBytes) {
        val lo = pcmFrame[i].toInt() and 0xFF
        val hi = pcmFrame[i + 1].toInt()
        val sample = ((hi shl 8) or lo).toShort().toDouble()
        sumSquares += sample * sample
        i += 2
    }
    val rms = sqrt(sumSquares / sampleCount) / 32_768.0
    return rms.toFloat().coerceIn(0f, 1f)
}

/**
 * Lightweight 16 kHz RMS speech-onset scorer with consecutive-frame debounce and cooldown.
 */
class EnergyOnsetWakeScorer(
    private val rmsThreshold: Float = 0.08f,
    private val requiredActiveFrames: Int = 3,
    private val cooldownFrames: Int = 45,
) : WakeFrameScorer {

    private var consecutiveActive = 0
    private var cooldownRemaining = 0

    override fun acceptsFrame(pcmFrame: ByteArray): Boolean {
        if (cooldownRemaining > 0) {
            cooldownRemaining -= 1
            consecutiveActive = 0
            return false
        }
        val rms = calculateNormalizedRms(pcmFrame)
        if (rms >= rmsThreshold) {
            consecutiveActive += 1
            if (consecutiveActive >= requiredActiveFrames) {
                consecutiveActive = 0
                cooldownRemaining = cooldownFrames
                return true
            }
        } else {
            consecutiveActive = 0
        }
        return false
    }

    override fun reset() {
        consecutiveActive = 0
        cooldownRemaining = 0
    }
}

/**
 * Dependency-free [WakeDetector] backed by a pluggable [WakeFrameScorer].
 */
class WakeWordEngine(
    private val scorer: WakeFrameScorer = EnergyOnsetWakeScorer(),
) : WakeDetector {

    private val lock = Any()
    private val released = AtomicBoolean(false)

    private val _onWakeDetected = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val onWakeDetected: SharedFlow<Unit> = _onWakeDetected.asSharedFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    override fun startListening() {
        if (released.get()) return
        synchronized(lock) {
            if (released.get()) return
            scorer.reset()
            _isListening.value = true
        }
    }

    override fun stopListening() {
        synchronized(lock) {
            _isListening.value = false
            scorer.reset()
        }
    }

    override fun processFrame(pcmFrame: ByteArray) {
        if (released.get() || !_isListening.value) return
        // Ignore empty or non-16-bit-aligned frames before invoking the scorer.
        if (pcmFrame.size < 2 || (pcmFrame.size and 1) != 0) return

        val detected = synchronized(lock) {
            if (released.get() || !_isListening.value) {
                false
            } else {
                scorer.acceptsFrame(pcmFrame)
            }
        }
        if (detected) {
            _onWakeDetected.tryEmit(Unit)
        }
    }

    /** Explicit manual/diagnostic wake hook for UI buttons or testing. */
    fun triggerManualWake() {
        if (!released.get() && _isListening.value) {
            _onWakeDetected.tryEmit(Unit)
        }
    }

    override fun release() {
        if (released.getAndSet(true)) return
        synchronized(lock) {
            _isListening.value = false
            scorer.reset()
        }
    }
}
