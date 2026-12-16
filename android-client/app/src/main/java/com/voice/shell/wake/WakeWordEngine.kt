package com.voice.shell.wake

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pluggable frame scorer allowing dependency-free onset detection and offline
 * openWakeWord ONNX inference without touching [com.voice.shell.service.VoiceForegroundService].
 */
fun interface WakeFrameScorer : AutoCloseable {
    fun acceptsFrame(pcmFrame: ByteArray): Boolean
    fun reset() {}
    override fun close() {}
}

/**
 * Computes linear normalized [0.0, 1.0] RMS energy from signed 16-bit little-endian PCM bytes.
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
 * Maps linear RMS into a perceptual [0.0, 1.0] dBFS meter (-48 dBFS -> 0.0, -6 dBFS -> 1.0).
 */
internal fun rmsToDisplayLevel(rms: Float): Float {
    if (rms <= 0.0001f) return 0f
    val db = 20.0 * log10(rms.toDouble())
    return ((db + 48.0) / 42.0).toFloat().coerceIn(0f, 1f)
}

/**
 * Lightweight 16 kHz RMS speech-onset scorer with consecutive-frame debounce and cooldown.
 */
class EnergyOnsetWakeScorer(
    private val rmsThreshold: Float = 0.025f,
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

internal interface OpenWakeWordBackend : AutoCloseable {
    fun computeMelFrames(samplesWithOverlap: FloatArray): Array<FloatArray>
    fun computeEmbedding(melWindow76x32: FloatArray): FloatArray
    fun predictWakeScore(embeddings16x96: FloatArray): Float
}

/**
 * Pure-Kotlin 3-stage streaming pipeline matching `dscripka/openWakeWord`:
 * accumulates 32 ms (512-sample) PCM frames into 80 ms (1,280-sample) chunks,
 * extracts melspectrogram -> speech embeddings -> keyword classifier score.
 */
internal class OpenWakeWordPipeline(
    private val backend: OpenWakeWordBackend,
    private val threshold: Float = 0.5f,
    private val warmupFrames: Int = 5,
    private val cooldownChunks: Int = 18,
) : WakeFrameScorer {

    private val pendingSamples = ArrayList<Float>(CHUNK_SAMPLES * 2)
    private val rawTailOverlap = FloatArray(MEL_OVERLAP_SAMPLES)
    private val melBuffer = ArrayDeque<FloatArray>(MEL_BUFFER_MAX_FRAMES)
    private val featureBuffer = ArrayDeque<FloatArray>(FEATURE_BUFFER_MAX_FRAMES)

    private var processedChunks = 0
    private var cooldownRemaining = 0

    init {
        reset()
    }

    override fun acceptsFrame(pcmFrame: ByteArray): Boolean {
        val alignedBytes = pcmFrame.size and 1.inv()
        if (alignedBytes == 0) return false

        var i = 0
        while (i < alignedBytes) {
            val lo = pcmFrame[i].toInt() and 0xFF
            val hi = pcmFrame[i + 1].toInt()
            // openWakeWord melspectrogram.onnx expects float32 in signed int16 scale [-32768, 32767].
            pendingSamples.add(((hi shl 8) or lo).toShort().toFloat())
            i += 2
        }

        var triggered = false
        while (pendingSamples.size >= CHUNK_SAMPLES) {
            val chunk = FloatArray(CHUNK_SAMPLES) { idx -> pendingSamples[idx] }
            pendingSamples.subList(0, CHUNK_SAMPLES).clear()
            if (processChunk(chunk)) {
                triggered = true
            }
        }
        return triggered
    }

    override fun reset() {
        pendingSamples.clear()
        rawTailOverlap.fill(0f)
        melBuffer.clear()
        repeat(MEL_WINDOW_FRAMES) {
            melBuffer.addLast(FloatArray(MEL_BINS) { 1.0f })
        }
        featureBuffer.clear()
        repeat(FEATURE_WINDOW_FRAMES) {
            featureBuffer.addLast(FloatArray(EMBEDDING_DIM))
        }
        processedChunks = 0
        cooldownRemaining = 0
    }

    override fun close() {
        backend.close()
    }

    private fun processChunk(chunk: FloatArray): Boolean {
        val melInput = FloatArray(MEL_OVERLAP_SAMPLES + CHUNK_SAMPLES)
        System.arraycopy(rawTailOverlap, 0, melInput, 0, MEL_OVERLAP_SAMPLES)
        System.arraycopy(chunk, 0, melInput, MEL_OVERLAP_SAMPLES, CHUNK_SAMPLES)
        System.arraycopy(chunk, CHUNK_SAMPLES - MEL_OVERLAP_SAMPLES, rawTailOverlap, 0, MEL_OVERLAP_SAMPLES)

        val newMelFrames = backend.computeMelFrames(melInput)
        for (frame in newMelFrames) {
            if (melBuffer.size >= MEL_BUFFER_MAX_FRAMES) {
                melBuffer.removeFirst()
            }
            melBuffer.addLast(frame)
        }

        val melWindow = FloatArray(MEL_WINDOW_FRAMES * MEL_BINS)
        val melStart = melBuffer.size - MEL_WINDOW_FRAMES
        for (row in 0 until MEL_WINDOW_FRAMES) {
            System.arraycopy(melBuffer[melStart + row], 0, melWindow, row * MEL_BINS, MEL_BINS)
        }
        val embedding = backend.computeEmbedding(melWindow)
        if (featureBuffer.size >= FEATURE_BUFFER_MAX_FRAMES) {
            featureBuffer.removeFirst()
        }
        featureBuffer.addLast(embedding)

        processedChunks += 1
        if (cooldownRemaining > 0) {
            cooldownRemaining -= 1
            return false
        }
        if (processedChunks <= warmupFrames || featureBuffer.size < FEATURE_WINDOW_FRAMES) {
            return false
        }

        val featureWindow = FloatArray(FEATURE_WINDOW_FRAMES * EMBEDDING_DIM)
        val featStart = featureBuffer.size - FEATURE_WINDOW_FRAMES
        for (row in 0 until FEATURE_WINDOW_FRAMES) {
            System.arraycopy(featureBuffer[featStart + row], 0, featureWindow, row * EMBEDDING_DIM, EMBEDDING_DIM)
        }
        val score = backend.predictWakeScore(featureWindow)
        if (score >= threshold) {
            cooldownRemaining = cooldownChunks
            return true
        }
        return false
    }

    companion object {
        const val CHUNK_SAMPLES = 1_280
        const val MEL_OVERLAP_SAMPLES = 480
        const val MEL_BINS = 32
        const val MEL_WINDOW_FRAMES = 76
        const val MEL_BUFFER_MAX_FRAMES = 970
        const val EMBEDDING_DIM = 96
        const val FEATURE_WINDOW_FRAMES = 16
        const val FEATURE_BUFFER_MAX_FRAMES = 120
    }
}

private class OrtOpenWakeWordBackend(
    context: Context,
    assetDir: String = "openwakeword",
    wakeModelName: String = "hey_jarvis_v0.1.onnx",
) : OpenWakeWordBackend {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession
    private val wakeSession: OrtSession
    private val melInputName: String
    private val embInputName: String
    private val wakeInputName: String

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }
        try {
            melSession = env.createSession(
                context.assets.open("$assetDir/melspectrogram.onnx").use { it.readBytes() },
                opts,
            )
            embSession = env.createSession(
                context.assets.open("$assetDir/embedding_model.onnx").use { it.readBytes() },
                opts,
            )
            wakeSession = env.createSession(
                context.assets.open("$assetDir/$wakeModelName").use { it.readBytes() },
                opts,
            )
            melInputName = melSession.inputNames.first()
            embInputName = embSession.inputNames.first()
            wakeInputName = wakeSession.inputNames.first()
            Log.i("WakeWordEngine", "Loaded openWakeWord ONNX models ($wakeModelName)")
        } finally {
            opts.close()
        }
    }

    override fun computeMelFrames(samplesWithOverlap: FloatArray): Array<FloatArray> {
        val shape = longArrayOf(1L, samplesWithOverlap.size.toLong())
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(samplesWithOverlap), shape).use { input ->
            melSession.run(mapOf(melInputName to input)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                val frameCount = fb.remaining() / OpenWakeWordPipeline.MEL_BINS
                Array(frameCount) {
                    FloatArray(OpenWakeWordPipeline.MEL_BINS) {
                        fb.get() / 10.0f + 2.0f
                    }
                }
            }
        }
    }

    override fun computeEmbedding(melWindow76x32: FloatArray): FloatArray {
        val shape = longArrayOf(
            1L,
            OpenWakeWordPipeline.MEL_WINDOW_FRAMES.toLong(),
            OpenWakeWordPipeline.MEL_BINS.toLong(),
            1L,
        )
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(melWindow76x32), shape).use { input ->
            embSession.run(mapOf(embInputName to input)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val fb = outTensor.floatBuffer
                FloatArray(OpenWakeWordPipeline.EMBEDDING_DIM) { fb.get() }
            }
        }
    }

    override fun predictWakeScore(embeddings16x96: FloatArray): Float {
        val shape = longArrayOf(
            1L,
            OpenWakeWordPipeline.FEATURE_WINDOW_FRAMES.toLong(),
            OpenWakeWordPipeline.EMBEDDING_DIM.toLong(),
        )
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(embeddings16x96), shape).use { input ->
            wakeSession.run(mapOf(wakeInputName to input)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val score = outTensor.floatBuffer.get()
                if (score >= 0.25f) {
                    Log.d("WakeWordEngine", "openWakeWord score=$score")
                }
                score
            }
        }
    }

    override fun close() {
        runCatching { wakeSession.close() }
        runCatching { embSession.close() }
        runCatching { melSession.close() }
    }
}

internal fun createDefaultWakeWordEngine(context: Context): WakeWordEngine {
    val scorer: WakeFrameScorer = runCatching {
        OpenWakeWordPipeline(OrtOpenWakeWordBackend(context.applicationContext))
    }.onFailure { err ->
        Log.w("WakeWordEngine", "Falling back to EnergyOnsetWakeScorer: ${err.message}")
    }.getOrElse {
        EnergyOnsetWakeScorer()
    }
    return WakeWordEngine(scorer = scorer)
}

/**
 * Offline [WakeDetector] backed by a pluggable [WakeFrameScorer] (defaults to [EnergyOnsetWakeScorer]
 * on pure JVM or [OpenWakeWordPipeline] via [createDefaultWakeWordEngine] on Android).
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
            runCatching { scorer.close() }
        }
    }
}
