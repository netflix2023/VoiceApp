package com.voice.shell.wake

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ShellMode {
    IDLE_WAKE,
    PUSH_TO_TALK,
    LIVE,
    SILENT,
}

enum class VoicePhase {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    CONFIRM_NEEDED,
    ERROR,
}

sealed interface ModeEvent {
    data object SessionStarted : ModeEvent
    data object SessionStopped : ModeEvent
    data object WakeDetected : ModeEvent
    data class PushToTalkChanged(val active: Boolean) : ModeEvent
    data class SetMode(val mode: ShellMode) : ModeEvent
    data object BargeIn : ModeEvent
    data class PhaseChanged(val phase: VoicePhase) : ModeEvent
    data object TurnCompleted : ModeEvent
    data class Error(val message: String) : ModeEvent
}

data class ModeState(
    val isActive: Boolean = false,
    val mode: ShellMode = ShellMode.IDLE_WAKE,
    val phase: VoicePhase = VoicePhase.IDLE,
)

/**
 * Pure-Kotlin deterministic state machine governing operating modes,
 * Command/Live re-arming, Silent audio suppression, and barge-in rules.
 */
class ModeStateMachine(initialState: ModeState = ModeState()) {

    private val lock = Any()
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<ModeState> = _state.asStateFlow()

    fun dispatch(event: ModeEvent): ModeState = synchronized(lock) {
        val current = _state.value
        val next = reduce(current, event)
        _state.value = next
        next
    }

    fun reset() {
        synchronized(lock) {
            _state.value = ModeState()
        }
    }

    private fun reduce(current: ModeState, event: ModeEvent): ModeState = when (event) {
        ModeEvent.SessionStarted -> current.copy(
            isActive = true,
            phase = if (current.mode == ShellMode.LIVE) VoicePhase.LISTENING else VoicePhase.IDLE,
        )

        ModeEvent.SessionStopped -> current.copy(
            isActive = false,
            phase = VoicePhase.IDLE,
        )

        ModeEvent.WakeDetected -> {
            if (current.isActive && current.mode == ShellMode.IDLE_WAKE) {
                current.copy(phase = VoicePhase.LISTENING)
            } else {
                current
            }
        }

        is ModeEvent.PushToTalkChanged -> {
            if (!current.isActive) {
                current
            } else if (event.active) {
                current.copy(mode = ShellMode.PUSH_TO_TALK, phase = VoicePhase.LISTENING)
            } else if (current.mode == ShellMode.PUSH_TO_TALK && current.phase == VoicePhase.LISTENING) {
                current.copy(phase = VoicePhase.THINKING)
            } else {
                current
            }
        }

        is ModeEvent.SetMode -> {
            val nextPhase = when {
                !current.isActive -> VoicePhase.IDLE
                event.mode == ShellMode.LIVE -> VoicePhase.LISTENING
                else -> VoicePhase.IDLE
            }
            current.copy(mode = event.mode, phase = nextPhase)
        }

        ModeEvent.BargeIn -> {
            if (current.isActive && current.mode != ShellMode.SILENT) {
                current.copy(phase = VoicePhase.LISTENING)
            } else {
                current
            }
        }

        is ModeEvent.PhaseChanged -> {
            if (!current.isActive) {
                current
            } else if (current.mode == ShellMode.SILENT && event.phase == VoicePhase.SPEAKING) {
                // Spoken TTS playback is suppressed in SILENT mode.
                current.copy(phase = VoicePhase.IDLE)
            } else {
                current.copy(phase = event.phase)
            }
        }

        ModeEvent.TurnCompleted -> {
            if (!current.isActive) {
                current
            } else {
                val nextPhase = if (current.mode == ShellMode.LIVE) VoicePhase.LISTENING else VoicePhase.IDLE
                current.copy(phase = nextPhase)
            }
        }

        is ModeEvent.Error -> current.copy(phase = VoicePhase.ERROR)
    }
}
