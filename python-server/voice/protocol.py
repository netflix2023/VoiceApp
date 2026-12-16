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


class SessionState(StrEnum):
    """Voice session state machine states."""

    IDLE = "idle"
    LISTENING = "listening"
    THINKING = "thinking"
    EXECUTING = "executing"
    SPEAKING = "speaking"


class ClientEventType(StrEnum):
    """JSON control events sent from client to server."""

    WAKE_TRIGGERED = "WAKE_TRIGGERED"
    SESSION_START = "SESSION_START"
    SET_VOICE = "SET_VOICE"
    SET_MODE = "SET_MODE"
    END_OF_UTTERANCE = "END_OF_UTTERANCE"
    BARGE_IN = "BARGE_IN"
    SESSION_END = "SESSION_END"
    PING = "ping"


class ServerEventType(StrEnum):
    """JSON control events sent from server to client."""

    STATE_CHANGED = "STATE_CHANGED"
    PLAY_CUE = "PLAY_CUE"
    THINKING_STATUS = "THINKING_STATUS"
    CLEAR_AUDIO = "CLEAR_AUDIO"
    VOICE_CHANGED = "VOICE_CHANGED"
    MODE_CHANGED = "MODE_CHANGED"
    ERROR = "ERROR"
    PONG = "pong"


_CLIENT_EVENT_ALIASES: dict[str, ClientEventType] = {
    "session.start": ClientEventType.SESSION_START,
    "session.stop": ClientEventType.SESSION_END,
    "mode.set": ClientEventType.SET_MODE,
    "barge_in": ClientEventType.BARGE_IN,
    "ping": ClientEventType.PING,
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

