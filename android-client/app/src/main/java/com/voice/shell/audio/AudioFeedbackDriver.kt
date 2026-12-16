package com.voice.shell.audio

/**
 * Non-verbal earcon states aligned with `docs/MVP.md`.
 */
enum class AudioCue {
    LISTENING,
    THINKING,
    DONE,
    ERROR,
    CONFIRM_NEEDED,
}

/**
 * Deep-module contract owning earcon cues, media audio-focus ducking,
 * and interruptible 16 kHz mono PCM playback.
 */
interface AudioFeedbackDriver {
    /** Plays a short non-verbal earcon corresponding to [cue]. */
    fun playCue(cue: AudioCue)

    /** Requests transient ducking focus for background media; returns true if granted. */
    fun duckMedia(): Boolean

    /** Abandons transient ducking focus so background media returns to normal volume. */
    fun restoreMedia()

    /**
     * Writes raw 16 kHz mono 16-bit LE PCM audio to playback output.
     * Empty inputs are ignored; 2-byte sample alignment is preserved and playback aborts promptly on [stopPlayback].
     */
    suspend fun playPcm(pcm: ByteArray)

    /**
     * Synchronously pauses and flushes active TTS playback for immediate (<50 ms) barge-in cutoff.
     */
    fun stopPlayback()

    /** Releases SoundPool, AudioTrack, and any held media focus; idempotent. */
    fun release()
}
