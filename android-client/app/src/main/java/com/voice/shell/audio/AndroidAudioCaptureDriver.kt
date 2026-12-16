package com.voice.shell.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

internal data class CaptureDeviceDescriptor(
    val id: Int,
    val type: AudioInputType,
    val label: String,
)

internal interface CaptureSession {
    fun applyDevice(device: CaptureDeviceDescriptor?)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
    fun close()
}

internal interface CaptureBackend {
    fun hasRecordAudioPermission(): Boolean
    fun hasBluetoothConnectPermission(): Boolean
    fun listInputDevices(): List<CaptureDeviceDescriptor>
    fun openSession(initialDevice: CaptureDeviceDescriptor?): CaptureSession
}

internal fun applyPcmGain(pcm: ByteArray, length: Int, gain: Float) {
    if (gain == 1.0f || length < 2) return
    var i = 0
    while (i + 1 < length) {
        val lo = pcm[i].toInt() and 0xFF
        val hi = pcm[i + 1].toInt()
        val sample = ((hi shl 8) or lo).toShort().toInt()
        val boosted = (sample * gain).toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        pcm[i] = (boosted and 0xFF).toByte()
        pcm[i + 1] = ((boosted ushr 8) and 0xFF).toByte()
        i += 2
    }
}

internal fun selectCaptureDevice(
    devices: List<CaptureDeviceDescriptor>,
    preference: AudioInputPreference,
): CaptureDeviceDescriptor? {
    val priority = when (preference) {
        AudioInputPreference.AUTO -> listOf(
            AudioInputType.BLUETOOTH_BLE,
            AudioInputType.BLUETOOTH_SCO,
            AudioInputType.WIRED_HEADSET,
            AudioInputType.BUILTIN_MIC,
            AudioInputType.UNKNOWN,
        )
        AudioInputPreference.BLUETOOTH_ONLY -> listOf(
            AudioInputType.BLUETOOTH_BLE,
            AudioInputType.BLUETOOTH_SCO,
        )
        AudioInputPreference.BUILTIN_MIC -> listOf(
            AudioInputType.BUILTIN_MIC,
        )
    }
    for (targetType in priority) {
        devices.firstOrNull { it.type == targetType }?.let { return it }
    }
    return null
}

/**
 * Android implementation of [AudioCaptureDriver] backed by [AudioRecord],
 * hardware AEC/NS/AGC effects, and Bluetooth SCO/BLE input routing.
 */
class AndroidAudioCaptureDriver internal constructor(
    private val backend: CaptureBackend,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AudioCaptureDriver {

    constructor(context: Context) : this(
        backend = PlatformCaptureBackend(context.applicationContext),
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val sessionLock = Any()
    private val released = AtomicBoolean(false)

    private val _pcmFrames = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val pcmFrames: Flow<ByteArray> = _pcmFrames.asSharedFlow()

    private val _activeInput = MutableStateFlow(AudioInputRoute())
    override val activeInput: StateFlow<AudioInputRoute> = _activeInput.asStateFlow()

    private val _isCapturing = MutableStateFlow(false)
    override val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    @Volatile
    private var preferredInput: AudioInputPreference = AudioInputPreference.AUTO
    private var activeSession: CaptureSession? = null
    private var captureJob: Job? = null

    override suspend fun startCapture(): Result<Unit> = stateMutex.withLock {
        if (released.get()) {
            return@withLock Result.failure(IllegalStateException("AudioCaptureDriver has been released"))
        }
        if (_isCapturing.value) {
            return@withLock Result.success(Unit)
        }
        if (!backend.hasRecordAudioPermission()) {
            return@withLock Result.failure(SecurityException("RECORD_AUDIO permission not granted"))
        }

        val preference = preferredInput
        if (preference == AudioInputPreference.BLUETOOTH_ONLY && !backend.hasBluetoothConnectPermission()) {
            return@withLock Result.failure(SecurityException("BLUETOOTH_CONNECT permission not granted"))
        }

        val targetDevice = resolveTargetDevice(preference)
        if (preference == AudioInputPreference.BLUETOOTH_ONLY && targetDevice == null) {
            return@withLock Result.failure(
                IllegalStateException("Bluetooth microphone requested but no Bluetooth input device is connected"),
            )
        }

        return@withLock try {
            val session = backend.openSession(targetDevice)
            synchronized(sessionLock) {
                activeSession = session
            }
            _activeInput.value = targetDevice.toRoute(preference)
            _isCapturing.value = true
            captureJob = scope.launch { readLoop(session) }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            closeActiveSession()
            _isCapturing.value = false
            Result.failure(t)
        }
    }

    override suspend fun stopCapture() {
        stateMutex.withLock {
            stopCaptureLocked()
        }
    }

    override fun setPreferredInput(preference: AudioInputPreference) {
        preferredInput = preference
        if (released.get()) return

        val targetDevice = resolveTargetDevice(preference)
        synchronized(sessionLock) {
            activeSession?.applyDevice(targetDevice)
        }
        if (targetDevice != null || preference != AudioInputPreference.BLUETOOTH_ONLY) {
            _activeInput.value = targetDevice.toRoute(preference)
        } else {
            _activeInput.value = AudioInputRoute()
        }
    }

    override fun release() {
        if (released.getAndSet(true)) return
        captureJob?.cancel()
        captureJob = null
        closeActiveSession()
        _isCapturing.value = false
        _activeInput.value = AudioInputRoute()
        scope.cancel()
    }

    private suspend fun stopCaptureLocked() {
        val job = captureJob
        captureJob = null
        closeActiveSession()
        job?.cancelAndJoin()
        _isCapturing.value = false
    }

    private suspend fun readLoop(session: CaptureSession) {
        val readBuffer = ByteArray(PcmAudioFormat.FRAME_BYTES)
        val frameBuffer = ByteArray(PcmAudioFormat.FRAME_BYTES)
        var frameOffset = 0
        try {
            while (currentCoroutineContext().isActive && !released.get()) {
                val bytesRead = session.read(readBuffer, 0, readBuffer.size)
                if (bytesRead < 0) break
                if (bytesRead == 0) {
                    yield()
                    continue
                }

                // Assemble fixed 1,024-byte (32 ms) frames even when HAL/SCO delivers partial reads.
                var readOffset = 0
                while (readOffset < bytesRead) {
                    val copyLen = minOf(bytesRead - readOffset, PcmAudioFormat.FRAME_BYTES - frameOffset)
                    System.arraycopy(readBuffer, readOffset, frameBuffer, frameOffset, copyLen)
                    frameOffset += copyLen
                    readOffset += copyLen
                    if (frameOffset == PcmAudioFormat.FRAME_BYTES) {
                        _pcmFrames.emit(frameBuffer.copyOf())
                        frameOffset = 0
                    }
                }
            }
        } finally {
            synchronized(sessionLock) {
                if (activeSession === session) {
                    activeSession = null
                    runCatching { session.close() }
                    _isCapturing.value = false
                }
            }
        }
    }

    private fun resolveTargetDevice(preference: AudioInputPreference): CaptureDeviceDescriptor? {
        val allowBluetooth = backend.hasBluetoothConnectPermission()
        val devices = backend.listInputDevices().filter { descriptor ->
            allowBluetooth ||
                (descriptor.type != AudioInputType.BLUETOOTH_BLE && descriptor.type != AudioInputType.BLUETOOTH_SCO)
        }
        return selectCaptureDevice(devices, preference)
    }

    private fun closeActiveSession() {
        val sessionToClose = synchronized(sessionLock) {
            activeSession.also { activeSession = null }
        }
        if (sessionToClose != null) {
            runCatching { sessionToClose.close() }
        }
    }

    private fun CaptureDeviceDescriptor?.toRoute(preference: AudioInputPreference): AudioInputRoute {
        if (this != null) {
            return AudioInputRoute(
                type = type,
                label = label,
                isBluetoothActive = type == AudioInputType.BLUETOOTH_BLE || type == AudioInputType.BLUETOOTH_SCO,
            )
        }
        return if (preference == AudioInputPreference.BUILTIN_MIC) {
            AudioInputRoute(type = AudioInputType.BUILTIN_MIC, label = "Phone Mic", isBluetoothActive = false)
        } else {
            AudioInputRoute()
        }
    }
}

private class PlatformCaptureBackend(
    private val context: Context,
) : CaptureBackend {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    override fun hasRecordAudioPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun listInputDevices(): List<CaptureDeviceDescriptor> =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource }
            .map { info ->
                CaptureDeviceDescriptor(
                    id = info.id,
                    type = mapDeviceType(info.type),
                    label = info.productName?.toString()?.takeIf { it.isNotBlank() } ?: defaultLabel(mapDeviceType(info.type)),
                )
            }

    @SuppressLint("MissingPermission")
    override fun openSession(initialDevice: CaptureDeviceDescriptor?): CaptureSession {
        val minBuffer = AudioRecord.getMinBufferSize(
            PcmAudioFormat.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(
            if (minBuffer > 0) minBuffer * 2 else 0,
            PcmAudioFormat.FRAME_BYTES * 8,
        )
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(PcmAudioFormat.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord failed to initialize (state=${record.state})")
        }

        val effects = attachHardwareDsp(record.audioSessionId)
        val session = PlatformCaptureSession(audioManager, record, effects)
        try {
            session.applyDevice(initialDevice)
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord failed to enter recording state")
            }
            return session
        } catch (t: Throwable) {
            session.close()
            throw t
        }
    }

    private fun attachHardwareDsp(audioSessionId: Int): List<AudioEffect> {
        val attached = mutableListOf<AudioEffect>()
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(audioSessionId) }.getOrNull()?.let { aec ->
                runCatching { aec.enabled = true }
                attached += aec
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(audioSessionId) }.getOrNull()?.let { ns ->
                runCatching { ns.enabled = true }
                attached += ns
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            runCatching { AutomaticGainControl.create(audioSessionId) }.getOrNull()?.let { agc ->
                runCatching { agc.enabled = true }
                attached += agc
            }
        }
        return attached
    }

    private class PlatformCaptureSession(
        private val audioManager: AudioManager,
        private val record: AudioRecord,
        private val effects: List<AudioEffect>,
    ) : CaptureSession {
        private val closed = AtomicBoolean(false)

        override fun applyDevice(device: CaptureDeviceDescriptor?) {
            if (closed.get()) return
            val inputDevice = if (device != null) {
                audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == device.id }
            } else {
                null
            }
            record.setPreferredDevice(inputDevice)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (device != null && isExternalRoute(device.type)) {
                    val commDevice = audioManager.availableCommunicationDevices
                        .firstOrNull { mapDeviceType(it.type) == device.type }
                    if (commDevice != null) {
                        audioManager.setCommunicationDevice(commDevice)
                    }
                } else {
                    audioManager.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                if (device?.type == AudioInputType.BLUETOOTH_SCO) {
                    runCatching { audioManager.startBluetoothSco() }
                } else {
                    runCatching { audioManager.stopBluetoothSco() }
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed.get()) return -1
            return try {
                val bytesRead = record.read(buffer, offset, length, AudioRecord.READ_BLOCKING)
                if (bytesRead > 1 && offset == 0) {
                    applyPcmGain(buffer, bytesRead, DEFAULT_HARDWARE_INPUT_GAIN)
                }
                bytesRead
            } catch (_: IllegalStateException) {
                -1
            }
        }

        override fun close() {
            if (closed.getAndSet(true)) return
            runCatching { record.stop() }
            runCatching { record.release() }
            effects.forEach { effect -> runCatching { effect.release() } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audioManager.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching { audioManager.stopBluetoothSco() }
            }
        }
    }

    companion object {
        // +9.5 dB preamp lifts quiet Bluetooth SCO / VOICE_COMMUNICATION speech without clipping.
        private const val DEFAULT_HARDWARE_INPUT_GAIN = 3.0f

        private fun isExternalRoute(type: AudioInputType): Boolean =
            type == AudioInputType.BLUETOOTH_BLE ||
                type == AudioInputType.BLUETOOTH_SCO ||
                type == AudioInputType.WIRED_HEADSET

        private fun mapDeviceType(androidType: Int): AudioInputType {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && androidType == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                return AudioInputType.BLUETOOTH_BLE
            }
            return when (androidType) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioInputType.BLUETOOTH_SCO
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioInputType.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioInputType.BUILTIN_MIC
                else -> AudioInputType.UNKNOWN
            }
        }

        private fun defaultLabel(type: AudioInputType): String = when (type) {
            AudioInputType.BLUETOOTH_BLE -> "Bluetooth LE Audio"
            AudioInputType.BLUETOOTH_SCO -> "Bluetooth SCO"
            AudioInputType.WIRED_HEADSET -> "Wired Headset"
            AudioInputType.BUILTIN_MIC -> "Phone Mic"
            AudioInputType.UNKNOWN -> "Default"
        }
    }
}
