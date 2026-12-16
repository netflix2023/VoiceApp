package com.voice.shell.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioContractsTest {

    @Test
    fun pcmAudioFormatMatchesFixed32msProtocolContract() {
        assertEquals(16_000, PcmAudioFormat.SAMPLE_RATE_HZ)
        assertEquals(1, PcmAudioFormat.CHANNEL_COUNT)
        assertEquals(16, PcmAudioFormat.BITS_PER_SAMPLE)
        assertEquals(2, PcmAudioFormat.BYTES_PER_SAMPLE)
        assertEquals(32, PcmAudioFormat.FRAME_DURATION_MS)
        assertEquals(512, PcmAudioFormat.FRAME_SAMPLES)
        assertEquals(1_024, PcmAudioFormat.FRAME_BYTES)

        val expectedBytes =
            (PcmAudioFormat.SAMPLE_RATE_HZ *
                PcmAudioFormat.CHANNEL_COUNT *
                PcmAudioFormat.BYTES_PER_SAMPLE *
                PcmAudioFormat.FRAME_DURATION_MS) / 1000
        assertEquals(expectedBytes, PcmAudioFormat.FRAME_BYTES)
    }

    @Test
    fun audioModelsAndEnumsCoverExpectedDefaultsAndMvpStates() {
        val defaultRoute = AudioInputRoute()
        assertEquals(AudioInputType.UNKNOWN, defaultRoute.type)
        assertEquals("Default", defaultRoute.label)
        assertFalse(defaultRoute.isBluetoothActive)

        assertEquals(
            setOf(
                AudioCue.LISTENING,
                AudioCue.THINKING,
                AudioCue.DONE,
                AudioCue.ERROR,
                AudioCue.CONFIRM_NEEDED,
            ),
            AudioCue.entries.toSet(),
        )
        assertEquals(
            setOf(
                AudioInputPreference.AUTO,
                AudioInputPreference.BLUETOOTH_ONLY,
                AudioInputPreference.BUILTIN_MIC,
            ),
            AudioInputPreference.entries.toSet(),
        )
        assertEquals(
            setOf(
                AudioInputType.UNKNOWN,
                AudioInputType.BUILTIN_MIC,
                AudioInputType.BLUETOOTH_SCO,
                AudioInputType.BLUETOOTH_BLE,
                AudioInputType.WIRED_HEADSET,
            ),
            AudioInputType.entries.toSet(),
        )
    }

    @Test
    fun captureDriverEmitsAligned16kHzMonoFramesAndManagesLifecycle() = runTest {
        val driver = FakeAudioCaptureDriver()
        assertFalse(driver.isCapturing.value)

        val collectFrames = async { driver.pcmFrames.take(2).toList() }
        testScheduler.runCurrent()

        assertTrue(driver.startCapture().isSuccess)
        assertTrue(driver.isCapturing.value)
        // Idempotent second startCapture while already capturing.
        assertTrue(driver.startCapture().isSuccess)
        assertTrue(driver.isCapturing.value)

        val frame1 = generateSinePcmFrame(frequencyHz = 440.0, amplitude = 8_000)
        val frame2 = generateSinePcmFrame(frequencyHz = 880.0, amplitude = 6_000)
        driver.emitFrame(frame1)
        driver.emitFrame(frame2)

        val received = collectFrames.await()
        assertEquals(2, received.size)
        assertEquals(PcmAudioFormat.FRAME_BYTES, received[0].size)
        assertEquals(PcmAudioFormat.FRAME_BYTES, received[1].size)
        assertArrayEquals(frame1, received[0])
        assertArrayEquals(frame2, received[1])

        driver.stopCapture()
        assertFalse(driver.isCapturing.value)
        // Safe to call stopCapture when already stopped.
        driver.stopCapture()
        assertFalse(driver.isCapturing.value)
    }

    @Test
    fun captureDriverReturnsFailureWhenPermissionOrHardwareInitFails() = runTest {
        val driver = FakeAudioCaptureDriver(
            startFailure = SecurityException("RECORD_AUDIO permission not granted"),
        )

        val result = driver.startCapture()

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertFalse(driver.isCapturing.value)
    }

    @Test
    fun captureDriverRoutesInputAccordingToPreference() = runTest {
        val driver = FakeAudioCaptureDriver(bluetoothConnected = true)

        driver.setPreferredInput(AudioInputPreference.AUTO)
        assertEquals(AudioInputType.BLUETOOTH_BLE, driver.activeInput.value.type)
        assertTrue(driver.activeInput.value.isBluetoothActive)

        driver.setPreferredInput(AudioInputPreference.BUILTIN_MIC)
        assertEquals(AudioInputType.BUILTIN_MIC, driver.activeInput.value.type)
        assertFalse(driver.activeInput.value.isBluetoothActive)

        val noBtDriver = FakeAudioCaptureDriver(bluetoothConnected = false)
        noBtDriver.setPreferredInput(AudioInputPreference.BLUETOOTH_ONLY)
        assertTrue(noBtDriver.startCapture().isFailure)
        assertFalse(noBtDriver.isCapturing.value)
    }

    @Test
    fun captureDriverReleaseIsIdempotentAndResetsCapturingState() = runTest {
        val driver = FakeAudioCaptureDriver()
        assertTrue(driver.startCapture().isSuccess)
        assertTrue(driver.isCapturing.value)

        driver.release()
        driver.release()

        assertFalse(driver.isCapturing.value)
        assertEquals(AudioInputRoute(), driver.activeInput.value)
    }

    @Test
    fun feedbackDriverPlaysAllCuesAndHandlesMediaDuckRestoreLifecycle() {
        val driver = FakeAudioFeedbackDriver(grantAudioFocus = true)
        AudioCue.entries.forEach { driver.playCue(it) }
        assertEquals(AudioCue.entries, driver.playedCues)

        assertTrue(driver.duckMedia())
        assertTrue(driver.isMediaDucked)
        driver.restoreMedia()
        assertFalse(driver.isMediaDucked)
        // Safe to call restoreMedia when not ducked.
        driver.restoreMedia()
        assertFalse(driver.isMediaDucked)

        val deniedDriver = FakeAudioFeedbackDriver(grantAudioFocus = false)
        assertFalse(deniedDriver.duckMedia())
        assertFalse(deniedDriver.isMediaDucked)
    }

    @Test
    fun feedbackDriverHandlesRealisticPcmAndBoundaryChunksSafely() = runTest {
        val driver = FakeAudioFeedbackDriver()
        val realFrame = generateSinePcmFrame(frequencyHz = 440.0, amplitude = 10_000)

        // Boundary 1: empty buffer is ignored cleanly.
        driver.playPcm(ByteArray(0))
        // Boundary 2: odd-length buffer is truncated to an even 16-bit sample boundary.
        driver.playPcm(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
        // Realistic 16 kHz mono PCM frame.
        driver.playPcm(realFrame)

        assertEquals(2, driver.playedChunks.size)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04), driver.playedChunks[0])
        assertArrayEquals(realFrame, driver.playedChunks[1])
    }

    @Test
    fun feedbackDriverStopPlaybackHaltsActiveStreamAndReleaseRestoresFocus() = runTest {
        val driver = FakeAudioFeedbackDriver(grantAudioFocus = true, suspendPlayback = true)
        assertTrue(driver.duckMedia())
        assertTrue(driver.isMediaDucked)

        val playbackJob = async {
            driver.playPcm(generateSinePcmFrame(frequencyHz = 523.25, amplitude = 9_000))
        }
        testScheduler.runCurrent()
        assertTrue(driver.isPlaying)

        // Immediate synchronous barge-in flush must cancel active playback without waiting.
        driver.stopPlayback()
        playbackJob.await()

        assertFalse(driver.isPlaying)
        assertEquals(1, driver.flushCount)
        assertTrue(driver.playedChunks.isEmpty())

        driver.release()
        driver.release()
        assertFalse(driver.isMediaDucked)
    }

    private fun generateSinePcmFrame(frequencyHz: Double, amplitude: Int): ByteArray {
        val bytes = ByteArray(PcmAudioFormat.FRAME_BYTES)
        for (sampleIndex in 0 until PcmAudioFormat.FRAME_SAMPLES) {
            val angle = 2.0 * PI * frequencyHz * sampleIndex / PcmAudioFormat.SAMPLE_RATE_HZ
            val sample = (sin(angle) * amplitude).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val byteIndex = sampleIndex * PcmAudioFormat.BYTES_PER_SAMPLE
            bytes[byteIndex] = (sample and 0xFF).toByte()
            bytes[byteIndex + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private class FakeAudioCaptureDriver(
        private val bluetoothConnected: Boolean = false,
        private val startFailure: Throwable? = null,
    ) : AudioCaptureDriver {
        private val _pcmFrames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        override val pcmFrames: Flow<ByteArray> = _pcmFrames.asSharedFlow()

        private val _activeInput = MutableStateFlow(AudioInputRoute())
        override val activeInput: StateFlow<AudioInputRoute> = _activeInput.asStateFlow()

        private val _isCapturing = MutableStateFlow(false)
        override val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        private var preference: AudioInputPreference = AudioInputPreference.AUTO

        override suspend fun startCapture(): Result<Unit> {
            if (_isCapturing.value) return Result.success(Unit)
            startFailure?.let { return Result.failure(it) }
            if (preference == AudioInputPreference.BLUETOOTH_ONLY && !bluetoothConnected) {
                return Result.failure(IllegalStateException("Bluetooth mic requested but unavailable"))
            }
            applyRoute()
            _isCapturing.value = true
            return Result.success(Unit)
        }

        override suspend fun stopCapture() {
            _isCapturing.value = false
        }

        override fun setPreferredInput(preference: AudioInputPreference) {
            this.preference = preference
            applyRoute()
        }

        override fun release() {
            _isCapturing.value = false
            _activeInput.value = AudioInputRoute()
        }

        suspend fun emitFrame(frame: ByteArray) {
            require(frame.size == PcmAudioFormat.FRAME_BYTES) {
                "Expected ${PcmAudioFormat.FRAME_BYTES}-byte PCM frame, got ${frame.size}"
            }
            if (_isCapturing.value) {
                _pcmFrames.emit(frame)
            }
        }

        private fun applyRoute() {
            _activeInput.value = when (preference) {
                AudioInputPreference.BUILTIN_MIC -> AudioInputRoute(
                    type = AudioInputType.BUILTIN_MIC,
                    label = "Phone Mic",
                    isBluetoothActive = false,
                )
                AudioInputPreference.BLUETOOTH_ONLY,
                AudioInputPreference.AUTO -> if (bluetoothConnected) {
                    AudioInputRoute(
                        type = AudioInputType.BLUETOOTH_BLE,
                        label = "Bluetooth Earbuds",
                        isBluetoothActive = true,
                    )
                } else {
                    AudioInputRoute(
                        type = AudioInputType.BUILTIN_MIC,
                        label = "Phone Mic",
                        isBluetoothActive = false,
                    )
                }
            }
        }
    }

    private class FakeAudioFeedbackDriver(
        private val grantAudioFocus: Boolean = true,
        private val suspendPlayback: Boolean = false,
    ) : AudioFeedbackDriver {
        val playedCues = mutableListOf<AudioCue>()
        val playedChunks = mutableListOf<ByteArray>()
        var isMediaDucked: Boolean = false
            private set
        var isPlaying: Boolean = false
            private set
        var flushCount: Int = 0
            private set

        private var activePlaybackGate: CompletableDeferred<Boolean>? = null

        override fun playCue(cue: AudioCue) {
            playedCues += cue
        }

        override fun duckMedia(): Boolean {
            if (!grantAudioFocus) return false
            isMediaDucked = true
            return true
        }

        override fun restoreMedia() {
            isMediaDucked = false
        }

        override suspend fun playPcm(pcm: ByteArray) {
            val alignedLength = pcm.size and 1.inv()
            if (alignedLength == 0) return

            val aligned = if (alignedLength == pcm.size) pcm else pcm.copyOf(alignedLength)
            isPlaying = true
            try {
                if (suspendPlayback) {
                    val gate = CompletableDeferred<Boolean>().also { activePlaybackGate = it }
                    val completedNormally = gate.await()
                    if (!completedNormally) return
                }
                playedChunks += aligned
            } finally {
                isPlaying = false
                activePlaybackGate = null
            }
        }

        override fun stopPlayback() {
            flushCount += 1
            isPlaying = false
            activePlaybackGate?.complete(false)
        }

        override fun release() {
            stopPlayback()
            restoreMedia()
        }
    }
}
