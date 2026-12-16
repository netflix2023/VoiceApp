import time
from uuid import uuid4

from config.loader import AppConfig
from voice.protocol import (
    AudioCue,
    ClientEvent,
    ClientEventType,
    OperatingMode,
    ServerEvent,
    ServerEventType,
    SessionState,
    validate_pcm_frame,
)

MAX_CONSECUTIVE_ERRORS: int = 10


class VoiceSessionManager:
    """Manages state, mode, voice profile, and barge-in transitions for one voice connection."""

    def __init__(self, config: AppConfig) -> None:
        self.config: AppConfig = config
        self.session_id: str = str(uuid4())
        self.state: SessionState = SessionState.IDLE
        self.mode: OperatingMode = OperatingMode.COMMAND
        self.voice_id: str = config.tts.default_voice
        self.frames_received: int = 0
        self.consecutive_errors: int = 0
        self.last_activity_at: float = time.monotonic()

    def record_user_activity(self, now: float | None = None) -> None:
        """Refresh the idle-timeout activity timestamp on user speech/control input."""
        self.last_activity_at = time.monotonic() if now is None else now

    def check_idle_timeout(self, now: float | None = None) -> list[ServerEvent]:
        """Return to IDLE with AudioCue.DONE if Conversation Mode stays silent past timeout."""
        if (
            self.state != SessionState.LISTENING
            or self.mode != OperatingMode.CONVERSATION
        ):
            return []
        current = time.monotonic() if now is None else now
        if current - self.last_activity_at < self.config.session.live_idle_timeout_secs:
            return []
        self.state = SessionState.IDLE
        return [
            ServerEvent(
                type=ServerEventType.PLAY_CUE,
                payload={"cue": AudioCue.DONE},
            ),
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                payload={"state": self.state},
            ),
        ]

    def record_error(self) -> bool:
        """Increment consecutive error count; return True when disconnect threshold exceeded."""
        self.consecutive_errors += 1
        return self.consecutive_errors > MAX_CONSECUTIVE_ERRORS

    def reset_errors(self) -> None:
        """Reset consecutive error counter after a valid frame."""
        self.consecutive_errors = 0

    def handle_audio_frame(self, frame: bytes) -> list[ServerEvent]:
        """Validate a 1,024-byte PCM frame; accept in active non-silent states and ignore in IDLE/SILENT."""
        validate_pcm_frame(frame)
        if self.state == SessionState.IDLE or self.mode == OperatingMode.SILENT:
            return []
        self.frames_received += 1
        return []

    def handle_client_event(self, event: ClientEvent) -> list[ServerEvent]:
        """Process a validated ClientEvent and return resulting ServerEvents."""
        handlers = {
            ClientEventType.SESSION_START: self._on_session_activate,
            ClientEventType.END_OF_UTTERANCE: self._on_end_of_utterance,
            ClientEventType.BARGE_IN: self._on_barge_in,
            ClientEventType.VOICE_SET: self._on_set_voice,
            ClientEventType.MODE_SET: self._on_set_mode,
            ClientEventType.TEXT_INPUT: self._on_text_input,
            ClientEventType.SESSION_STOP: self._on_session_end,
            ClientEventType.PING: self._on_ping,
        }
        return handlers[event.type](event)

    def start_executing(self, summary: str = "Processing request...") -> list[ServerEvent]:
        """Transition THINKING -> EXECUTING with a concise status summary."""
        if self.state != SessionState.THINKING:
            raise ValueError(
                f"Cannot enter EXECUTING from state '{self.state.value}'"
            )
        self.state = SessionState.EXECUTING
        return [
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                payload={"state": self.state},
            ),
            ServerEvent(
                type=ServerEventType.THINKING_STATUS,
                payload={"summary": summary},
            ),
        ]

    def start_speaking(self) -> list[ServerEvent]:
        """Transition THINKING or EXECUTING -> SPEAKING when TTS playback starts."""
        if self.state not in {SessionState.THINKING, SessionState.EXECUTING}:
            raise ValueError(
                f"Cannot enter SPEAKING from state '{self.state.value}'"
            )
        self.state = SessionState.SPEAKING
        return [
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                payload={"state": self.state},
            )
        ]

    def finish_speaking(self) -> list[ServerEvent]:
        """Transition SPEAKING -> IDLE (command/silent mode) or LISTENING (conversation mode)."""
        if self.state != SessionState.SPEAKING:
            raise ValueError(
                f"Cannot finish speaking from state '{self.state.value}'"
            )
        next_state = (
            SessionState.LISTENING
            if self.mode == OperatingMode.CONVERSATION
            else SessionState.IDLE
        )
        self.state = next_state
        return [
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                payload={"state": self.state},
            )
        ]

    def _on_session_activate(self, event: ClientEvent) -> list[ServerEvent]:
        was_speaking = self.state == SessionState.SPEAKING
        if "session_id" in event.payload and event.payload["session_id"]:
            self.session_id = str(event.payload["session_id"])
        if "mode" in event.payload:
            self.mode = self._parse_mode(event.payload["mode"])
        if "voice_id" in event.payload and event.payload["voice_id"]:
            self.voice_id = self._resolve_voice_id(str(event.payload["voice_id"]))

        self.state = (
            SessionState.IDLE
            if self.mode == OperatingMode.SILENT
            else SessionState.LISTENING
        )
        self.record_user_activity()

        events: list[ServerEvent] = []
        if was_speaking:
            events.append(
                ServerEvent(
                    type=ServerEventType.AUDIO_STOP,
                    id=event.id,
                    payload={"reason": "cancel"},
                )
            )
        events.append(
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                id=event.id,
                payload={"state": self.state},
            )
        )
        if self.mode != OperatingMode.SILENT:
            events.append(
                ServerEvent(
                    type=ServerEventType.PLAY_CUE,
                    id=event.id,
                    payload={"cue": AudioCue.LISTENING},
                )
            )
        events.append(
            ServerEvent(
                type=ServerEventType.SESSION_READY,
                id=event.id,
                payload={
                    "session_id": self.session_id,
                    "active_mode": self.mode,
                    "voice_id": self.voice_id,
                },
            )
        )
        return events

    def _on_end_of_utterance(self, event: ClientEvent) -> list[ServerEvent]:
        if self.state == SessionState.IDLE:
            raise ValueError(
                f"Cannot handle {event.type.value} from state '{self.state.value}'"
            )
        if self.state != SessionState.LISTENING:
            return []
        self.state = SessionState.THINKING
        events = [
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                id=event.id,
                payload={"state": self.state},
            )
        ]
        if self.mode != OperatingMode.SILENT:
            events.append(
                ServerEvent(
                    type=ServerEventType.PLAY_CUE,
                    id=event.id,
                    payload={"cue": AudioCue.THINKING},
                )
            )
        return events

    def _on_barge_in(self, event: ClientEvent) -> list[ServerEvent]:
        if self.state == SessionState.SPEAKING:
            self.state = (
                SessionState.IDLE
                if self.mode == OperatingMode.SILENT
                else SessionState.LISTENING
            )
            self.record_user_activity()
            events = [
                ServerEvent(
                    type=ServerEventType.AUDIO_STOP,
                    id=event.id,
                    payload={"reason": "barge_in"},
                ),
                ServerEvent(
                    type=ServerEventType.STATE_CHANGED,
                    id=event.id,
                    payload={"state": self.state},
                ),
            ]
            if self.mode != OperatingMode.SILENT:
                events.append(
                    ServerEvent(
                        type=ServerEventType.PLAY_CUE,
                        id=event.id,
                        payload={"cue": AudioCue.LISTENING},
                    )
                )
            return events

        if self.state in {SessionState.THINKING, SessionState.EXECUTING}:
            self.state = (
                SessionState.IDLE
                if self.mode == OperatingMode.SILENT
                else SessionState.LISTENING
            )
            self.record_user_activity()
            return [
                ServerEvent(
                    type=ServerEventType.AUDIO_STOP,
                    id=event.id,
                    payload={"reason": "cancel"},
                ),
                ServerEvent(
                    type=ServerEventType.STATE_CHANGED,
                    id=event.id,
                    payload={"state": self.state},
                ),
            ]

        return []

    def _on_text_input(self, event: ClientEvent) -> list[ServerEvent]:
        raw_text = event.payload.get("text")
        if not isinstance(raw_text, str) or not raw_text.strip():
            raise ValueError("text.input requires non-empty payload.text")
        clean_text = raw_text.strip()
        self.record_user_activity()
        self.state = SessionState.THINKING
        events = [
            ServerEvent(
                type=ServerEventType.TRANSCRIPT_FINAL,
                id=event.id,
                payload={"role": "user", "text": clean_text},
            ),
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                id=event.id,
                payload={"state": self.state},
            ),
        ]
        if self.mode != OperatingMode.SILENT:
            events.append(
                ServerEvent(
                    type=ServerEventType.PLAY_CUE,
                    id=event.id,
                    payload={"cue": AudioCue.THINKING},
                )
            )
        return events

    def _on_set_voice(self, event: ClientEvent) -> list[ServerEvent]:
        voice_id = event.payload.get("voice_id")
        if not isinstance(voice_id, str) or not voice_id.strip():
            raise ValueError("voice.set requires non-empty payload.voice_id")
        resolved_id = self._resolve_voice_id(voice_id.strip())
        profile = self.config.get_voice(resolved_id)
        self.voice_id = profile.id
        return [
            ServerEvent(
                type=ServerEventType.VOICE_CHANGED,
                id=event.id,
                payload={"voice_id": profile.id, "name": profile.name},
            )
        ]

    def _on_set_mode(self, event: ClientEvent) -> list[ServerEvent]:
        mode = self._parse_mode(event.payload.get("mode"))
        was_speaking = self.state == SessionState.SPEAKING
        self.mode = mode
        self.record_user_activity()
        events: list[ServerEvent] = [
            ServerEvent(
                type=ServerEventType.MODE_CHANGED,
                id=event.id,
                payload={"mode": self.mode},
            )
        ]
        if mode == OperatingMode.SILENT:
            if was_speaking:
                events.append(
                    ServerEvent(
                        type=ServerEventType.AUDIO_STOP,
                        id=event.id,
                        payload={"reason": "cancel"},
                    )
                )
            if self.state != SessionState.IDLE:
                self.state = SessionState.IDLE
                events.append(
                    ServerEvent(
                        type=ServerEventType.STATE_CHANGED,
                        id=event.id,
                        payload={"state": self.state},
                    )
                )
        return events

    def _on_session_end(self, event: ClientEvent) -> list[ServerEvent]:
        events: list[ServerEvent] = []
        if self.state == SessionState.SPEAKING:
            events.append(
                ServerEvent(
                    type=ServerEventType.AUDIO_STOP,
                    id=event.id,
                    payload={"reason": "cancel"},
                )
            )
        self.state = SessionState.IDLE
        events.append(
            ServerEvent(
                type=ServerEventType.STATE_CHANGED,
                id=event.id,
                payload={"state": self.state},
            )
        )
        return events

    def _on_ping(self, event: ClientEvent) -> list[ServerEvent]:
        return [ServerEvent(type=ServerEventType.PONG, id=event.id)]

    def _resolve_voice_id(self, raw_voice_id: str) -> str:
        target = self.config.tts.default_voice if raw_voice_id == "default" else raw_voice_id
        return self.config.get_voice(target).id

    @staticmethod
    def _parse_mode(raw_mode: object) -> OperatingMode:
        if raw_mode in {"idle_wake", "push_to_talk", "command"}:
            return OperatingMode.COMMAND
        if raw_mode in {"live", "conversation"}:
            return OperatingMode.CONVERSATION
        if raw_mode == "silent":
            return OperatingMode.SILENT
        raise ValueError(f"Invalid operating mode: {raw_mode!r}")
