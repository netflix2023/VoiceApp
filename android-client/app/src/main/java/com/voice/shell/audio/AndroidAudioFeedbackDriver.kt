package com.voice.shell.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.SoundPool
import com.voice.shell.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal interface FeedbackBackend {
    fun playCue(cue: AudioCue)
    fun requestTransientDuckFocus(onFocusLost: () -> Unit): Boolean
    fun abandonTransientDuckFocus()
    fun writePcm(pcm: ByteArray, offset: Int, length: Int): Boolean
    fun pauseAndFlushPcm()
    fun release()
}

/**
 * Android implementation of [AudioFeedbackDriver] backed by [SoundPool] earcon `.wav` assets,
 * [AudioManager] transient ducking focus, and [AudioTrack] PCM streaming with immediate barge-in flush.
 */
class AndroidAudioFeedbackDriver internal constructor(
    private val backend: FeedbackBackend,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AudioFeedbackDriver {

    constructor(context: Context) : this(
        backend = PlatformFeedbackBackend(context.applicationContext),
    )

    private val focusLock = Any()
    private val released = AtomicBoolean(false)
    private val playbackGeneration = AtomicLong(0L)
    private var hasAudioFocus: Boolean = false

    override fun playCue(cue: AudioCue) {
        if (released.get()) return
        backend.playCue(cue)
    }

    override fun duckMedia(): Boolean = synchronized(focusLock) {
        if (released.get()) return@synchronized false
        if (hasAudioFocus) return@synchronized true

        val granted = backend.requestTransientDuckFocus {
            synchronized(focusLock) {
                hasAudioFocus = false
            }
            stopPlayback()
        }
        hasAudioFocus = granted
        granted
    }

    override fun restoreMedia() {
        val shouldAbandon = synchronized(focusLock) {
            if (!hasAudioFocus) {
                false
            } else {
                hasAudioFocus = false
                true
            }
        }
        if (shouldAbandon) {
            backend.abandonTransientDuckFocus()
        }
    }

    override suspend fun playPcm(pcm: ByteArray) {
        // Keep 16-bit PCM sample alignment intact; ignore empty or single-byte inputs.
        val alignedLength = pcm.size and 1.inv()
        if (alignedLength == 0 || released.get()) return

        val gen = playbackGeneration.get()
        withContext(ioDispatcher) {
            var offset = 0
            while (offset < alignedLength) {
                coroutineContext.ensureActive()
                if (released.get() || playbackGeneration.get() != gen) break

                val sliceLength = minOf(PcmAudioFormat.FRAME_BYTES, alignedLength - offset)
                val wrote = backend.writePcm(pcm, offset, sliceLength)
                if (!wrote) break
                offset += sliceLength
            }
        }
    }

    override fun stopPlayback() {
        playbackGeneration.incrementAndGet()
        backend.pauseAndFlushPcm()
    }

    override fun release() {
        if (released.getAndSet(true)) return
        stopPlayback()
        restoreMedia()
        backend.release()
    }
}

private class PlatformFeedbackBackend(
    context: Context,
) : FeedbackBackend {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val cueAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private val cueLock = Any()
    private val loadedSampleIds = mutableSetOf<Int>()
    private var pendingCue: AudioCue? = null
    private var cueReleased = false

    private val soundPool = SoundPool.Builder()
        .setMaxStreams(2)
        .setAudioAttributes(cueAttributes)
        .build()

    private val cueSampleIds: Map<AudioCue, Int>

    private val trackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var trackReleased = false

    private val focusLock = Any()
    private var activeFocusRequest: AudioFocusRequest? = null

    init {
        soundPool.setOnLoadCompleteListener { pool, sampleId, status ->
            if (status != 0) return@setOnLoadCompleteListener
            val cueToPlay = synchronized(cueLock) {
                if (cueReleased) return@setOnLoadCompleteListener
                loadedSampleIds += sampleId
                val pending = pendingCue
                if (pending != null && cueSampleIds[pending] == sampleId) {
                    pendingCue = null
                    sampleId
                } else {
                    null
                }
            }
            if (cueToPlay != null) {
                pool.play(cueToPlay, 1f, 1f, 1, 0, 1f)
            }
        }

        cueSampleIds = mapOf(
            AudioCue.LISTENING to soundPool.load(context, R.raw.listening, 1),
            AudioCue.THINKING to soundPool.load(context, R.raw.thinking, 1),
            AudioCue.DONE to soundPool.load(context, R.raw.done, 1),
            AudioCue.ERROR to soundPool.load(context, R.raw.error, 1),
            AudioCue.CONFIRM_NEEDED to soundPool.load(context, R.raw.confirm_needed, 1),
        )
    }

    override fun playCue(cue: AudioCue) {
        val sampleId = synchronized(cueLock) {
            if (cueReleased) return
            val id = cueSampleIds[cue] ?: return
            if (loadedSampleIds.contains(id)) {
                pendingCue = null
                id
            } else {
                pendingCue = cue
                null
            }
        }
        if (sampleId != null) {
            soundPool.play(sampleId, 1f, 1f, 1, 0, 1f)
        }
    }

    override fun requestTransientDuckFocus(onFocusLost: () -> Unit): Boolean = synchronized(focusLock) {
        val listener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            ) {
                onFocusLost()
            }
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(listener)
            .build()

        val result = audioManager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            activeFocusRequest = request
            true
        } else {
            false
        }
    }

    override fun abandonTransientDuckFocus() {
        val request = synchronized(focusLock) {
            activeFocusRequest.also { activeFocusRequest = null }
        }
        if (request != null) {
            audioManager.abandonAudioFocusRequest(request)
        }
    }

    override fun writePcm(pcm: ByteArray, offset: Int, length: Int): Boolean {
        val track = ensureTrackPlaying() ?: return false
        var remaining = length
        var currentOffset = offset
        while (remaining > 0) {
            val written = try {
                track.write(pcm, currentOffset, remaining, AudioTrack.WRITE_BLOCKING)
            } catch (_: IllegalStateException) {
                return false
            }
            if (written <= 0) return false
            currentOffset += written
            remaining -= written
        }
        return true
    }

    override fun pauseAndFlushPcm() {
        synchronized(trackLock) {
            audioTrack?.let { track ->
                runCatching { track.pause() }
                runCatching { track.flush() }
            }
        }
    }

    override fun release() {
        synchronized(cueLock) {
            cueReleased = true
            pendingCue = null
            loadedSampleIds.clear()
        }
        runCatching { soundPool.release() }

        val trackToRelease = synchronized(trackLock) {
            trackReleased = true
            audioTrack.also { audioTrack = null }
        }
        if (trackToRelease != null) {
            runCatching { trackToRelease.pause() }
            runCatching { trackToRelease.flush() }
            runCatching { trackToRelease.stop() }
            runCatching { trackToRelease.release() }
        }

        abandonTransientDuckFocus()
    }

    private fun ensureTrackPlaying(): AudioTrack? = synchronized(trackLock) {
        if (trackReleased) return@synchronized null
        val track = audioTrack ?: createAudioTrack().also { audioTrack = it }
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            // Clear any leftover bytes from an interrupted write race before resuming playback.
            if (track.playState == AudioTrack.PLAYSTATE_PAUSED) {
                runCatching { track.flush() }
            }
            runCatching { track.play() }.onFailure { return@synchronized null }
        }
        track
    }

    private fun createAudioTrack(): AudioTrack {
        val minBuffer = AudioTrack.getMinBufferSize(
            PcmAudioFormat.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(
            if (minBuffer > 0) minBuffer else 0,
            PcmAudioFormat.FRAME_BYTES * 4,
        )
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(PcmAudioFormat.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(speechAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}
