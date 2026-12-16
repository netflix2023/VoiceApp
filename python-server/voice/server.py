import json
from pathlib import Path
from typing import Any

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from pydantic import ValidationError

from config.loader import AppConfig, load_config
from voice.protocol import (
    FRAME_BYTES,
    SAMPLE_RATE,
    ClientEvent,
    ServerEvent,
    ServerEventType,
)
from voice.session import VoiceSessionManager

DEFAULT_CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


def create_app(config: AppConfig | None = None) -> FastAPI:
    """Create and configure the Phase 2 FastAPI voice server application."""
    app_config = config or load_config(DEFAULT_CONFIG_PATH)
    app = FastAPI(title="VoiceApp Brain", version="0.1.0")
    app.state.config = app_config
    app.state.active_session = None

    @app.get("/health")
    def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "sample_rate": SAMPLE_RATE,
            "frame_bytes": FRAME_BYTES,
            "default_voice": app_config.tts.default_voice,
        }

    @app.websocket("/ws/voice")
    async def ws_voice(websocket: WebSocket) -> None:
        await websocket.accept()
        session = VoiceSessionManager(app_config)
        app.state.active_session = session

        try:
            while True:
                message = await websocket.receive()
                if message.get("type") == "websocket.disconnect":
                    break

                if "text" in message and message["text"] is not None:
                    outgoing = _handle_text_message(session, message["text"])
                    await _send_events(websocket, outgoing)
                elif "bytes" in message and message["bytes"] is not None:
                    outgoing = _handle_binary_message(session, message["bytes"])
                    await _send_events(websocket, outgoing)
        except WebSocketDisconnect:
            pass
        finally:
            if app.state.active_session is session:
                app.state.active_session = None

    return app


def _handle_text_message(
    session: VoiceSessionManager, raw_text: str
) -> list[ServerEvent]:
    try:
        payload = json.loads(raw_text)
        event = ClientEvent.model_validate(payload)
        return session.handle_client_event(event)
    except (json.JSONDecodeError, ValidationError, ValueError) as exc:
        return [
            ServerEvent(
                type=ServerEventType.ERROR,
                payload={"code": "INVALID_EVENT", "message": str(exc)},
            )
        ]


def _handle_binary_message(
    session: VoiceSessionManager, data: bytes
) -> list[ServerEvent]:
    try:
        return session.handle_audio_frame(data)
    except ValueError as exc:
        return [
            ServerEvent(
                type=ServerEventType.ERROR,
                payload={"code": "INVALID_AUDIO_FRAME", "message": str(exc)},
            )
        ]


async def _send_events(websocket: WebSocket, events: list[ServerEvent]) -> None:
    for event in events:
        await websocket.send_text(event.model_dump_json())
