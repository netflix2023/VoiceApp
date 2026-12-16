from enum import StrEnum
from typing import Any

from pydantic import BaseModel, Field, field_validator

SAMPLE_RATE: int = 16000
CHANNELS: int = 1
BYTES_PER_SAMPLE: int = 2
FRAME_MS: int = 32
FRAME_SAMPLES: int = (SAMPLE_RATE * FRAME_MS) // 1000  # 512 samples
FRAME_BYTES: int = FRAME_SAMPLES * CHANNELS * BYTES_PER_SAMPLE  # 1024 bytes


class AudioCue(StrEnum):
    """Client-side auditory cue names aligned with MVP.md & DEC-004."""

    LISTENING = "listening"
    THINKING = "thinking"
    DONE = "done"
    ERROR = "error"
    CONFIRM_NEEDED = "confirm_needed"


class OperatingMode(StrEnum):
    """Conversation turn-taking mode."""

    COMMAND = "command"
    CONVERSATION = "conversation"
    SILENT = "silent"


class SessionState(StrEnum):
    """Voice session state machine states."""

    IDLE = "idle"
    LISTENING = "listening"
    THINKING = "thinking"
    EXECUTING = "executing"
    SPEAKING = "speaking"


class ClientEventType(StrEnum):
    """Canonical dotted JSON control events sent from client to server (with legacy aliases)."""

    SESSION_START = "session.start"
    WAKE_TRIGGERED = "session.start"  # legacy alias
    SESSION_STOP = "session.stop"
    SESSION_END = "session.stop"  # legacy alias
    MODE_SET = "mode.set"
    SET_MODE = "mode.set"  # legacy alias
    VOICE_SET = "voice.set"
    SET_VOICE = "voice.set"  # legacy alias
    END_OF_UTTERANCE = "end_of_utterance"
    BARGE_IN = "barge_in"
    TEXT_INPUT = "text.input"
    CONFIRM_RESPONSE = "confirm.response"
    RPC_RESULT = "rpc.result"
    PING = "ping"


class ServerEventType(StrEnum):
    """Canonical dotted JSON control events sent from server to client (with legacy aliases)."""

    SESSION_READY = "session.ready"
    STATE_CHANGED = "state.changed"
    AUDIO_STOP = "audio.stop"
    CLEAR_AUDIO = "audio.stop"  # legacy alias
    PLAY_CUE = "cue.play"
    CUE_PLAY = "cue.play"
    THINKING_STATUS = "thinking.status"
    VOICE_CHANGED = "voice.changed"
    MODE_CHANGED = "mode.changed"
    TRANSCRIPT_PARTIAL = "transcript.partial"
    TRANSCRIPT_FINAL = "transcript.final"
    CONFIRM_REQUEST = "confirm.request"
    RPC_REQUEST = "rpc.request"
    ERROR = "error"
    PONG = "pong"


_CLIENT_EVENT_ALIASES: dict[str, ClientEventType] = {
    "WAKE_TRIGGERED": ClientEventType.SESSION_START,
    "SESSION_START": ClientEventType.SESSION_START,
    "SESSION_END": ClientEventType.SESSION_STOP,
    "SET_MODE": ClientEventType.MODE_SET,
    "SET_VOICE": ClientEventType.VOICE_SET,
    "END_OF_UTTERANCE": ClientEventType.END_OF_UTTERANCE,
    "BARGE_IN": ClientEventType.BARGE_IN,
    "PING": ClientEventType.PING,
}


class ClientEvent(BaseModel):
    """Envelope for client -> server JSON control messages."""

    type: ClientEventType
    id: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)

    @field_validator("type", mode="before")
    @classmethod
    def _normalize_aliases(cls, value: Any) -> Any:
        if isinstance(value, str):
            return _CLIENT_EVENT_ALIASES.get(value, value)
        return value


class ServerEvent(BaseModel):
    """Envelope for server -> client JSON control messages."""

    type: ServerEventType
    id: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)


def validate_pcm_frame(frame: bytes) -> None:
    """Validate that a binary PCM frame matches 32 ms @ 16 kHz mono s16le (1,024 bytes)."""
    if len(frame) != FRAME_BYTES:
        raise ValueError(
            f"Expected {FRAME_BYTES}-byte PCM frame (32 ms @ 16 kHz mono), got {len(frame)} bytes"
        )
