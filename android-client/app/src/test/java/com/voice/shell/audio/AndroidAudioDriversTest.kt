package com.voice.shell.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidAudioDriversTest {

    @Test
    fun captureDriverAssemblesExact1024ByteFramesAcrossPartialReads() = runTest {
        val frame1 = generateSinePcm(samples = PcmAudioFormat.FRAME_SAMPLES, frequencyHz = 440.0)
        val frame2 = generateSinePcm(samples = PcmAudioFormat.FRAME_SAMPLES, frequencyHz = 880.0)
        val combined = frame1 + frame2

        // Simulate irregular Bluetooth SCO / HAL read sizes that split across the 1,024-byte boundary.
        val irregularChunks = listOf(
            combined.copyOfRange(0, 240),
            combined.copyOfRange(240, 640),
            combined.copyOfRange(640, 1024),
            combined.copyOfRange(1024, 1536),
            combined.copyOfRange(1536, 2048),
        )
        val session = FakeCaptureSession(chunksToEmit = irregularChunks)
        val backend = FakeCaptureBackend(
            devices = listOf(
                CaptureDeviceDescriptor(1, AudioInputType.BUILTIN_MIC, "Phone Mic"),
                CaptureDeviceDescriptor(2, AudioInputType.BLUETOOTH_BLE, "Galaxy Buds"),
            ),
            session = session,
        )
        val driver = AndroidAudioCaptureDriver(
            backend = backend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        val collected = async { driver.pcmFrames.take(2).toList() }
        testScheduler.runCurrent()

        assertTrue(driver.startCapture().isSuccess)
        assertTrue(driver.isCapturing.value)
        assertEquals(AudioInputType.BLUETOOTH_BLE, driver.activeInput.value.type)
        assertTrue(driver.activeInput.value.isBluetoothActive)

        val frames = collected.await()
        assertEquals(2, frames.size)
        assertEquals(PcmAudioFormat.FRAME_BYTES, frames[0].size)
        assertEquals(PcmAudioFormat.FRAME_BYTES, frames[1].size)
        assertArrayEquals(frame1, frames[0])
        assertArrayEquals(frame2, frames[1])

        driver.stopCapture()
        assertFalse(driver.isCapturing.value)
        assertTrue(session.closed)
    }

    @Test
    fun captureDriverPrioritizesBleThenScoThenWiredThenBuiltinAndSwitchesMidCapture() = runTest {
        val ble = CaptureDeviceDescriptor(10, AudioInputType.BLUETOOTH_BLE, "BLE Buds")
        val sco = CaptureDeviceDescriptor(11, AudioInputType.BLUETOOTH_SCO, "SCO Headset")
        val wired = CaptureDeviceDescriptor(12, AudioInputType.WIRED_HEADSET, "USB-C Headset")
        val builtin = CaptureDeviceDescriptor(13, AudioInputType.BUILTIN_MIC, "Phone Mic")

        assertEquals(ble, selectCaptureDevice(listOf(builtin, wired, sco, ble), AudioInputPreference.AUTO))
        assertEquals(sco, selectCaptureDevice(listOf(builtin, wired, sco), AudioInputPreference.AUTO))
        assertEquals(wired, selectCaptureDevice(listOf(builtin, wired), AudioInputPreference.AUTO))
        assertEquals(builtin, selectCaptureDevice(listOf(builtin), AudioInputPreference.AUTO))
        assertEquals(builtin, selectCaptureDevice(listOf(ble, sco, builtin), AudioInputPreference.BUILTIN_MIC))
        assertEquals(null, selectCaptureDevice(listOf(builtin, wired), AudioInputPreference.BLUETOOTH_ONLY))

        val session = FakeCaptureSession(chunksToEmit = emptyList(), blockUntilClosed = true)
        val backend = FakeCaptureBackend(devices = listOf(builtin, sco, ble), session = session)
        val driver = AndroidAudioCaptureDriver(
            backend = backend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertTrue(driver.startCapture().isSuccess)
        assertEquals(ble.id, session.appliedDevices.last()?.id)
        assertEquals(AudioInputType.BLUETOOTH_BLE, driver.activeInput.value.type)

        driver.setPreferredInput(AudioInputPreference.BUILTIN_MIC)
        assertEquals(builtin.id, session.appliedDevices.last()?.id)
        assertEquals(AudioInputType.BUILTIN_MIC, driver.activeInput.value.type)
        assertFalse(driver.activeInput.value.isBluetoothActive)

        driver.stopCapture()
        driver.release()
    }

    @Test
    fun captureDriverFailsCleanlyOnMissingPermissionsOrMissingBluetooth() = runTest {
        val deniedMicBackend = FakeCaptureBackend(hasRecordPermission = false)
        val deniedMicDriver = AndroidAudioCaptureDriver(
            backend = deniedMicBackend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val micResult = deniedMicDriver.startCapture()
        assertTrue(micResult.isFailure)
        assertTrue(micResult.exceptionOrNull() is SecurityException)
        assertFalse(deniedMicDriver.isCapturing.value)

        val noBtBackend = FakeCaptureBackend(
            devices = listOf(CaptureDeviceDescriptor(1, AudioInputType.BUILTIN_MIC, "Phone Mic")),
        )
        val btOnlyDriver = AndroidAudioCaptureDriver(
            backend = noBtBackend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        btOnlyDriver.setPreferredInput(AudioInputPreference.BLUETOOTH_ONLY)
        val btResult = btOnlyDriver.startCapture()
        assertTrue(btResult.isFailure)
        assertTrue(btResult.exceptionOrNull() is IllegalStateException)
        assertFalse(btOnlyDriver.isCapturing.value)

        val deniedBtPermBackend = FakeCaptureBackend(
            hasBluetoothPermission = false,
            devices = listOf(CaptureDeviceDescriptor(2, AudioInputType.BLUETOOTH_SCO, "BT")),
        )
        val btPermDriver = AndroidAudioCaptureDriver(
            backend = deniedBtPermBackend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        btPermDriver.setPreferredInput(AudioInputPreference.BLUETOOTH_ONLY)
        val btPermResult = btPermDriver.startCapture()
        assertTrue(btPermResult.isFailure)
        assertTrue(btPermResult.exceptionOrNull() is SecurityException)
    }

    @Test
    fun captureDriverStopOnReadErrorAndReleaseAreSafeAndIdempotent() = runTest {
        val session = FakeCaptureSession(chunksToEmit = emptyList(), terminalReadResult = -3)
        val backend = FakeCaptureBackend(
            devices = listOf(CaptureDeviceDescriptor(1, AudioInputType.BUILTIN_MIC, "Phone Mic")),
            session = session,
        )
        val driver = AndroidAudioCaptureDriver(
            backend = backend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertTrue(driver.startCapture().isSuccess)
        testScheduler.advanceUntilIdle()

        assertFalse(driver.isCapturing.value)
        assertTrue(session.closed)

        driver.release()
        driver.release()
        assertTrue(driver.startCapture().isFailure)
    }

    @Test
    fun applyPcmGainAmplifiesQuietSamplesAndClampsWithoutOverflow() {
        fun encodeSamples(vararg samples: Int): ByteArray {
            val out = ByteArray(samples.size * 2)
            samples.forEachIndexed { i, s ->
                out[i * 2] = (s and 0xFF).toByte()
                out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
            return out
        }
        fun decodeSample(pcm: ByteArray, index: Int): Int {
            val lo = pcm[index * 2].toInt() and 0xFF
            val hi = pcm[index * 2 + 1].toInt()
            return ((hi shl 8) or lo).toShort().toInt()
        }

        val pcm = encodeSamples(1_000, -1_500, 20_000, -20_000)
        applyPcmGain(pcm, pcm.size, gain = 3.0f)

        assertEquals(3_000, decodeSample(pcm, 0))
        assertEquals(-4_500, decodeSample(pcm, 1))
        assertEquals(Short.MAX_VALUE.toInt(), decodeSample(pcm, 2))
        assertEquals(Short.MIN_VALUE.toInt(), decodeSample(pcm, 3))
    }

    @Test
    fun feedbackDriverPlaysAllCuesAndIgnoresAfterRelease() {
        val backend = FakeFeedbackBackend()
        val driver = AndroidAudioFeedbackDriver(backend = backend)

        AudioCue.entries.forEach { driver.playCue(it) }
        assertEquals(AudioCue.entries, backend.playedCues)

        driver.release()
        driver.release()
        driver.playCue(AudioCue.DONE)
        assertEquals(AudioCue.entries, backend.playedCues)
        assertEquals(1, backend.releaseCalls)
    }

    @Test
    fun feedbackDriverManagesMediaDuckRestoreAndExternalFocusLossIdempotently() {
        val backend = FakeFeedbackBackend(grantFocus = true)
        val driver = AndroidAudioFeedbackDriver(backend = backend)

        assertTrue(driver.duckMedia())
        assertTrue(driver.duckMedia())
        assertEquals(1, backend.focusRequestCalls)

        driver.restoreMedia()
        driver.restoreMedia()
        assertEquals(1, backend.focusAbandonCalls)

        // Simulate focus granted, then external permanent focus loss (e.g., phone call).
        assertTrue(driver.duckMedia())
        backend.triggerExternalFocusLoss()
        assertEquals(1, backend.pauseFlushCalls)
        // Abandon should not fire if focus was already lost externally.
        driver.restoreMedia()
        assertEquals(1, backend.focusAbandonCalls)
        // Subsequent duck can re-acquire focus cleanly.
        assertTrue(driver.duckMedia())
        assertEquals(3, backend.focusRequestCalls)

        val deniedBackend = FakeFeedbackBackend(grantFocus = false)
        val deniedDriver = AndroidAudioFeedbackDriver(backend = deniedBackend)
        assertFalse(deniedDriver.duckMedia())
    }

    @Test
    fun feedbackDriverSlicesRealisticPcmAndEnforcesBoundaryAlignment() = runTest {
        val backend = FakeFeedbackBackend()
        val driver = AndroidAudioFeedbackDriver(
            backend = backend,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        // Empty array is ignored; odd-length array drops trailing single byte.
        driver.playPcm(ByteArray(0))
        driver.playPcm(byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x7F))

        val multiFramePcm = generateSinePcm(samples = 1_280, frequencyHz = 523.25) // 2,560 bytes
        driver.playPcm(multiFramePcm)

        assertEquals(listOf(4, 1024, 1024, 512), backend.writtenChunkSizes)
        val combinedWritten = backend.writtenBytes.toByteArray()
        assertArrayEquals(
            byteArrayOf(0x10, 0x20, 0x30, 0x40) + multiFramePcm,
            combinedWritten,
        )
    }

    @Test
    fun feedbackDriverStopPlaybackInterruptsInFlightWriteImmediatelyAndAllowsNextTurn() = runBlocking {
        val firstSliceStarted = CountDownLatch(1)
        val allowWriteToReturn = CountDownLatch(1)
        val backend = FakeFeedbackBackend(
            onWriteSlice = { sliceIndex ->
                if (sliceIndex == 0) {
                    firstSliceStarted.countDown()
                    allowWriteToReturn.await(2, TimeUnit.SECONDS)
                }
            },
            onPauseAndFlush = {
                allowWriteToReturn.countDown()
            },
        )
        val driver = AndroidAudioFeedbackDriver(backend = backend, ioDispatcher = Dispatchers.IO)

        val payload = generateSinePcm(samples = PcmAudioFormat.FRAME_SAMPLES * 4, frequencyHz = 440.0)
        val playbackJob = async(Dispatchers.Default) {
            driver.playPcm(payload)
        }

        assertTrue(firstSliceStarted.await(2, TimeUnit.SECONDS))
        driver.stopPlayback()
        playbackJob.await()

        assertEquals(1, backend.pauseFlushCalls)
        assertTrue(
            "Expected barge-in to abort before writing all 4 slices, got ${backend.writtenBytes.size} bytes",
            backend.writtenBytes.size < payload.size,
        )

        // Subsequent TTS turn must still play cleanly after barge-in flush.
        val nextTurn = generateSinePcm(samples = PcmAudioFormat.FRAME_SAMPLES, frequencyHz = 660.0)
        val beforeNextTurn = backend.writtenBytes.size
        driver.playPcm(nextTurn)
        assertEquals(beforeNextTurn + nextTurn.size, backend.writtenBytes.size)
        driver.release()
    }

    @Test
    fun feedbackDriverReleaseFlushesPlaybackAndAbandonsHeldFocus() {
        val backend = FakeFeedbackBackend(grantFocus = true)
        val driver = AndroidAudioFeedbackDriver(backend = backend)

        assertTrue(driver.duckMedia())
        driver.release()
        driver.release()

        assertEquals(1, backend.pauseFlushCalls)
        assertEquals(1, backend.focusAbandonCalls)
        assertEquals(1, backend.releaseCalls)
    }

    private fun generateSinePcm(samples: Int, frequencyHz: Double, amplitude: Int = 8_000): ByteArray {
        val bytes = ByteArray(samples * PcmAudioFormat.BYTES_PER_SAMPLE)
        for (i in 0 until samples) {
            val angle = 2.0 * PI * frequencyHz * i / PcmAudioFormat.SAMPLE_RATE_HZ
            val sample = (sin(angle) * amplitude).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val idx = i * PcmAudioFormat.BYTES_PER_SAMPLE
            bytes[idx] = (sample and 0xFF).toByte()
            bytes[idx + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private class FakeCaptureSession(
        private val chunksToEmit: List<ByteArray>,
        private val terminalReadResult: Int = 0,
        private val blockUntilClosed: Boolean = false,
    ) : CaptureSession {
        val appliedDevices = mutableListOf<CaptureDeviceDescriptor?>()
        @Volatile
        var closed: Boolean = false
        private var chunkIndex = 0
        private val closeLatch = CountDownLatch(1)

        override fun applyDevice(device: CaptureDeviceDescriptor?) {
            appliedDevices += device
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed) return -1
            if (chunkIndex < chunksToEmit.size) {
                val src = chunksToEmit[chunkIndex++]
                val copyCount = minOf(src.size, length)
                System.arraycopy(src, 0, buffer, offset, copyCount)
                return copyCount
            }
            if (blockUntilClosed) {
                closeLatch.await(2, TimeUnit.SECONDS)
                return -1
            }
            return terminalReadResult
        }

        override fun close() {
            closed = true
            closeLatch.countDown()
        }
    }

    private class FakeCaptureBackend(
        private val hasRecordPermission: Boolean = true,
        private val hasBluetoothPermission: Boolean = true,
        private val devices: List<CaptureDeviceDescriptor> = emptyList(),
        private val session: FakeCaptureSession = FakeCaptureSession(emptyList()),
    ) : CaptureBackend {
        override fun hasRecordAudioPermission(): Boolean = hasRecordPermission
        override fun hasBluetoothConnectPermission(): Boolean = hasBluetoothPermission
        override fun listInputDevices(): List<CaptureDeviceDescriptor> = devices
        override fun openSession(initialDevice: CaptureDeviceDescriptor?): CaptureSession {
            session.applyDevice(initialDevice)
            return session
        }
    }

    private class FakeFeedbackBackend(
        private val grantFocus: Boolean = true,
        private val onWriteSlice: ((sliceIndex: Int) -> Unit)? = null,
        private val onPauseAndFlush: (() -> Unit)? = null,
    ) : FeedbackBackend {
        val playedCues = java.util.Collections.synchronizedList(mutableListOf<AudioCue>())
        val writtenChunkSizes = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val writtenBytes = java.util.Collections.synchronizedList(mutableListOf<Byte>())
        var focusRequestCalls = 0
            private set
        var focusAbandonCalls = 0
            private set
        var pauseFlushCalls = 0
            private set
        var releaseCalls = 0
            private set
        private var focusLossHandler: (() -> Unit)? = null
        private var sliceCounter = 0

        override fun playCue(cue: AudioCue) {
            playedCues += cue
        }

        override fun requestTransientDuckFocus(onFocusLost: () -> Unit): Boolean {
            focusRequestCalls += 1
            if (!grantFocus) return false
            focusLossHandler = onFocusLost
            return true
        }

        override fun abandonTransientDuckFocus() {
            focusAbandonCalls += 1
            focusLossHandler = null
        }

        override fun writePcm(pcm: ByteArray, offset: Int, length: Int): Boolean {
            val idx = sliceCounter++
            onWriteSlice?.invoke(idx)
            writtenChunkSizes += length
            for (i in offset until (offset + length)) {
                writtenBytes += pcm[i]
            }
            return true
        }

        override fun pauseAndFlushPcm() {
            pauseFlushCalls += 1
            onPauseAndFlush?.invoke()
        }

        override fun release() {
            releaseCalls += 1
        }

        fun triggerExternalFocusLoss() {
            focusLossHandler?.invoke()
        }
    }
}
