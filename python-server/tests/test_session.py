import math
import struct
from pathlib import Path

import pytest

from config.loader import AppConfig, load_config
from voice.protocol import (
    FRAME_BYTES,
    FRAME_MS,
    FRAME_SAMPLES,
    SAMPLE_RATE,
    AudioCue,
    ClientEvent,
    ClientEventType,
    OperatingMode,
    ServerEventType,
    SessionState,
)
from voice.session import VoiceSessionManager

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


def make_sine_pcm_frame(freq_hz: float = 440.0) -> bytes:
    """Generate a realistic 32 ms (512-sample) 16 kHz mono signed-16-bit LE PCM frame."""
    samples = [
        int(12000 * math.sin(2.0 * math.pi * freq_hz * i / SAMPLE_RATE))
        for i in range(FRAME_SAMPLES)
    ]
    return struct.pack(f"<{FRAME_SAMPLES}h", *samples)


@pytest.fixture
def app_config() -> AppConfig:
    return load_config(CONFIG_PATH)


def test_protocol_constants() -> None:
    assert SAMPLE_RATE == 16000
    assert FRAME_MS == 32
    assert FRAME_SAMPLES == 512
    assert FRAME_BYTES == 1024


def test_command_mode_full_lifecycle(app_config: AppConfig) -> None:
    session = VoiceSessionManager(app_config)
    assert session.state == SessionState.IDLE
    assert session.mode == OperatingMode.COMMAND

    # IDLE -> LISTENING via WAKE_TRIGGERED (legacy alias) emits state.changed, cue.play, session.ready
    events = session.handle_client_event(
        ClientEvent(type=ClientEventType.WAKE_TRIGGERED, payload={"wake_word": "hey_jarvis"})
    )
    assert session.state == SessionState.LISTENING
    assert [e.type for e in events] == [
        ServerEventType.STATE_CHANGED,
        ServerEventType.PLAY_CUE,
        ServerEventType.SESSION_READY,
    ]
    assert events[0].type.value == "state.changed"
    assert events[1].type.value == "cue.play"
    assert events[1].payload["cue"] == AudioCue.LISTENING
    assert events[2].payload["active_mode"] == OperatingMode.COMMAND
    assert events[2].payload["voice_id"] == app_config.tts.default_voice

    # Accept realistic 1,024-byte 16 kHz PCM frame
    pcm = make_sine_pcm_frame()
    assert len(pcm) == FRAME_BYTES
    assert session.handle_audio_frame(pcm) == []
    assert session.frames_received == 1

    # LISTENING -> THINKING via END_OF_UTTERANCE
    events = session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))
    assert session.state == SessionState.THINKING
    assert [e.type for e in events] == [ServerEventType.STATE_CHANGED, ServerEventType.PLAY_CUE]
    assert events[1].payload["cue"] == AudioCue.THINKING

    # THINKING -> SPEAKING
    events = session.start_speaking()
    assert session.state == SessionState.SPEAKING
    assert events[0].type == ServerEventType.STATE_CHANGED

    # SPEAKING -> IDLE in COMMAND mode
    events = session.finish_speaking()
    assert session.state == SessionState.IDLE
    assert events[0].payload["state"] == SessionState.IDLE


def test_conversation_mode_returns_to_listening_and_barge_in_clears_audio(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)

    session.handle_client_event(
        ClientEvent(
            type=ClientEventType.SESSION_START,
            payload={"mode": OperatingMode.CONVERSATION},
        )
    )
    assert session.state == SessionState.LISTENING
    assert session.mode == OperatingMode.CONVERSATION

    session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))
    session.start_speaking()
    assert session.state == SessionState.SPEAKING

    # Barge-in during SPEAKING must emit audio.stop first and return to LISTENING
    events = session.handle_client_event(ClientEvent(type=ClientEventType.BARGE_IN))
    assert session.state == SessionState.LISTENING
    assert events[0].type == ServerEventType.AUDIO_STOP
    assert events[0].type.value == "audio.stop"
    assert events[0].payload["reason"] == "barge_in"
    assert events[1].type == ServerEventType.STATE_CHANGED
    assert events[1].payload["state"] == SessionState.LISTENING
    assert events[2].type == ServerEventType.PLAY_CUE
    assert events[2].payload["cue"] == AudioCue.LISTENING

    # Normal completion in CONVERSATION mode stays in LISTENING
    session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))
    session.start_speaking()
    events = session.finish_speaking()
    assert session.state == SessionState.LISTENING
    assert events[0].payload["state"] == SessionState.LISTENING


def test_set_voice_and_set_mode_validation(app_config: AppConfig) -> None:
    session = VoiceSessionManager(app_config)
    alt_voice_id = next(
        vid for vid in app_config.tts.voices if vid != app_config.tts.default_voice
    )

    events = session.handle_client_event(
        ClientEvent(type=ClientEventType.SET_VOICE, payload={"voice_id": alt_voice_id})
    )
    assert session.voice_id == alt_voice_id
    assert events[0].type == ServerEventType.VOICE_CHANGED
    assert events[0].payload["voice_id"] == alt_voice_id

    with pytest.raises(ValueError, match="Unknown voice profile"):
        session.handle_client_event(
            ClientEvent(type=ClientEventType.SET_VOICE, payload={"voice_id": "invalid"})
        )

    events = session.handle_client_event(
        ClientEvent(type=ClientEventType.SET_MODE, payload={"mode": "conversation"})
    )
    assert session.mode == OperatingMode.CONVERSATION
    assert events[0].type == ServerEventType.MODE_CHANGED

    with pytest.raises(ValueError, match="Invalid operating mode"):
        session.handle_client_event(
            ClientEvent(type=ClientEventType.SET_MODE, payload={"mode": "turbo"})
        )


def test_synthetic_pcm_and_invalid_transition_edge_cases(app_config: AppConfig) -> None:
    session = VoiceSessionManager(app_config)

    # Invalid transitions from IDLE
    with pytest.raises(ValueError, match="END_OF_UTTERANCE"):
        session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))


def test_executing_state_and_thinking_status_and_error_threshold(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.handle_client_event(ClientEvent(type=ClientEventType.SESSION_START))
    session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))

    events = session.start_executing("Running workspace check...")
    assert session.state == SessionState.EXECUTING
    assert [e.type for e in events] == [
        ServerEventType.STATE_CHANGED,
        ServerEventType.THINKING_STATUS,
    ]
    assert events[1].payload["summary"] == "Running workspace check..."

    # EXECUTING -> SPEAKING -> IDLE
    speak_events = session.start_speaking()
    assert session.state == SessionState.SPEAKING
    assert speak_events[0].type == ServerEventType.STATE_CHANGED

    # Error counter resets on success and trips after >10 consecutive errors
    for _ in range(10):
        assert session.record_error() is False
    session.reset_errors()
    for _ in range(10):
        assert session.record_error() is False
    assert session.record_error() is True

    session.finish_speaking()
    assert session.state == SessionState.IDLE


def test_synthetic_pcm_and_invalid_transition_edge_cases_continued(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)

    # Barge-in outside SPEAKING is an idempotent no-op (prevents race condition ERRORs)
    assert session.handle_client_event(ClientEvent(type=ClientEventType.BARGE_IN)) == []

    # Valid 1,024-byte PCM frame in IDLE is silently ignored (continuous mic safety)
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    assert session.frames_received == 0

    session.handle_client_event(ClientEvent(type=ClientEventType.SESSION_START))
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    assert session.frames_received == 1

    # Continuous full-duplex PCM accepted in THINKING, EXECUTING, and SPEAKING
    session.handle_client_event(ClientEvent(type=ClientEventType.END_OF_UTTERANCE))
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    session.start_executing("Working...")
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    session.start_speaking()
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    assert session.frames_received == 4

    # Empty, short, and oversized PCM frames rejected
    for bad_frame in (b"", b"\x00" * 640, b"\x00" * 2048):
        with pytest.raises(ValueError, match="1024"):
            session.handle_audio_frame(bad_frame)


def test_conversation_mode_idle_timeout_emits_done_and_returns_idle(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.handle_client_event(
        ClientEvent(
            type=ClientEventType.SESSION_START,
            payload={"mode": OperatingMode.CONVERSATION},
        )
    )
    assert session.state == SessionState.LISTENING

    # Before timeout (30s < 60s) -> no events
    assert session.check_idle_timeout(now=session.last_activity_at + 30.0) == []
    assert session.state == SessionState.LISTENING

    # At timeout (60s >= 60s) -> PLAY_CUE(done) + STATE_CHANGED(idle)
    events = session.check_idle_timeout(now=session.last_activity_at + 60.0)
    assert session.state == SessionState.IDLE
    assert [e.type for e in events] == [
        ServerEventType.PLAY_CUE,
        ServerEventType.STATE_CHANGED,
    ]
    assert events[0].payload["cue"] == AudioCue.DONE
    assert events[1].payload["state"] == SessionState.IDLE


def test_android_modes_default_voice_and_silent_text_input(app_config: AppConfig) -> None:
    session = VoiceSessionManager(app_config)

    # Android mode names map cleanly and "default" resolves to config default voice
    events = session.handle_client_event(
        ClientEvent(
            type="session.start",  # type: ignore[arg-type]
            payload={"mode": "idle_wake", "voice_id": "default"},
        )
    )
    assert session.mode == OperatingMode.COMMAND
    assert session.voice_id == app_config.tts.default_voice
    assert session.state == SessionState.LISTENING
    assert events[-1].type == ServerEventType.SESSION_READY

    # Switch to push_to_talk, live, and silent modes via canonical mode.set
    session.handle_client_event(ClientEvent(type="mode.set", payload={"mode": "push_to_talk"}))  # type: ignore[arg-type]
    assert session.mode == OperatingMode.COMMAND

    session.handle_client_event(ClientEvent(type="mode.set", payload={"mode": "live"}))  # type: ignore[arg-type]
    assert session.mode == OperatingMode.CONVERSATION

    silent_mode_events = session.handle_client_event(
        ClientEvent(type="mode.set", payload={"mode": "silent"})  # type: ignore[arg-type]
    )
    assert session.mode == OperatingMode.SILENT
    assert session.state == SessionState.IDLE
    assert [e.type for e in silent_mode_events] == [
        ServerEventType.MODE_CHANGED,
        ServerEventType.STATE_CHANGED,
    ]

    # Binary PCM frames in SILENT mode are ignored
    assert session.handle_audio_frame(b"\x00" * FRAME_BYTES) == []
    assert session.frames_received == 0

    # text.input transitions IDLE -> THINKING and emits transcript.final without audio cue in SILENT
    text_events = session.handle_client_event(
        ClientEvent(type="text.input", payload={"text": "Status check"})  # type: ignore[arg-type]
    )
    assert session.state == SessionState.THINKING
    assert [e.type for e in text_events] == [
        ServerEventType.TRANSCRIPT_FINAL,
        ServerEventType.STATE_CHANGED,
    ]
    assert text_events[0].payload == {"role": "user", "text": "Status check"}
    assert text_events[1].payload["state"] == SessionState.THINKING

    with pytest.raises(ValueError, match="text.input"):
        session.handle_client_event(
            ClientEvent(type="text.input", payload={"text": "   "})  # type: ignore[arg-type]
        )

