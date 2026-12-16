import asyncio
import json
import os
import secrets
from pathlib import Path
from typing import Any

from dotenv import load_dotenv
from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from pipecat.pipeline.runner import PipelineRunner
from pydantic import ValidationError

from agent.memory import MemoryStore, NeonMemoryStore
from config.loader import AppConfig, load_config
from voice.pipeline import VoicePipelineFactory
from voice.protocol import (
    FRAME_BYTES,
    SAMPLE_RATE,
    ClientEvent,
    ServerEvent,
    ServerEventType,
)
from voice.session import VoiceSessionManager

DEFAULT_CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


def create_app(
    config: AppConfig | None = None,
    pipeline_factory: VoicePipelineFactory | None = None,
    memory_store: MemoryStore | None = None,
) -> FastAPI:
    """Create and configure the Phase 2 FastAPI voice server application."""
    load_dotenv()
    app_config = config or load_config(DEFAULT_CONFIG_PATH)
    store: MemoryStore = memory_store or NeonMemoryStore(app_config.memory)
    factory = pipeline_factory
    use_pipeline = pipeline_factory is not None
    if factory is None:
        default_factory = VoicePipelineFactory(app_config, memory_store=store)
        if default_factory.has_credentials():
            factory = default_factory
            use_pipeline = True
    elif factory.memory_store is None:
        factory.memory_store = store

    app = FastAPI(title="VoiceApp Brain", version="0.1.0")
    app.state.config = app_config
    app.state.memory_store = store
    app.state.pipeline_factory = factory
    app.state.active_session = None

    @app.get("/health")
    def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "sample_rate": SAMPLE_RATE,
            "frame_bytes": FRAME_BYTES,
            "default_voice": app_config.tts.default_voice,
            "pipeline_enabled": use_pipeline,
        }

    @app.websocket("/ws/voice")
    async def ws_voice(websocket: WebSocket) -> None:
        if not _is_authorized(websocket, app_config):
            await websocket.close(code=4401)
            return

        await websocket.accept()
        session = VoiceSessionManager(app_config)
        app.state.active_session = session
        active_task = None
        watchdog = asyncio.create_task(
            _idle_watchdog(websocket, session, lambda: active_task)
        )

        try:
            if use_pipeline and factory is not None:
                active_task = factory.build_task(websocket, session)
                runner = PipelineRunner(handle_sigint=False)
                await runner.run(active_task)
            else:
                await _run_state_loop(websocket, session)
        except WebSocketDisconnect:
            pass
        finally:
            watchdog.cancel()
            store.summarize_and_archive(session.session_id)
            if app.state.active_session is session:
                app.state.active_session = None

    return app


def _is_authorized(websocket: WebSocket, config: AppConfig) -> bool:
    expected = os.getenv(config.session.auth_token_env, "").strip()
    if not expected:
        return True
    auth_header = websocket.headers.get("authorization", "")
    token = ""
    if auth_header.lower().startswith("bearer "):
        token = auth_header[7:].strip()
    elif "token" in websocket.query_params:
        token = websocket.query_params["token"].strip()
    return bool(token) and secrets.compare_digest(token, expected)


async def _idle_watchdog(
    websocket: WebSocket,
    session: VoiceSessionManager,
    get_task: Any,
) -> None:
    try:
        while True:
            await asyncio.sleep(1.0)
            events = session.check_idle_timeout()
            if events:
                await _send_events(websocket, events)
                task = get_task()
                if task is not None:
                    await task.cancel()
                break
    except (asyncio.CancelledError, WebSocketDisconnect, RuntimeError):
        pass


async def _run_state_loop(
    websocket: WebSocket, session: VoiceSessionManager
) -> None:
    while True:
        message = await websocket.receive()
        if message.get("type") == "websocket.disconnect":
            break

        if "text" in message and message["text"] is not None:
            outgoing, ok = _handle_text_message(session, message["text"])
        elif "bytes" in message and message["bytes"] is not None:
            outgoing, ok = _handle_binary_message(session, message["bytes"])
        else:
            continue

        should_close = False
        if ok:
            session.reset_errors()
        else:
            should_close = session.record_error()

        await _send_events(websocket, outgoing)
        if should_close:
            await websocket.close(code=1008)
            break


def _handle_text_message(
    session: VoiceSessionManager, raw_text: str
) -> tuple[list[ServerEvent], bool]:
    try:
        payload = json.loads(raw_text)
        event = ClientEvent.model_validate(payload)
        return session.handle_client_event(event), True
    except (json.JSONDecodeError, ValidationError, ValueError) as exc:
        return (
            [
                ServerEvent(
                    type=ServerEventType.ERROR,
                    payload={"code": "INVALID_EVENT", "message": str(exc)},
                )
            ],
            False,
        )


def _handle_binary_message(
    session: VoiceSessionManager, data: bytes
) -> tuple[list[ServerEvent], bool]:
    try:
        return session.handle_audio_frame(data), True
    except ValueError as exc:
        return (
            [
                ServerEvent(
                    type=ServerEventType.ERROR,
                    payload={"code": "INVALID_AUDIO_FRAME", "message": str(exc)},
                )
            ],
            False,
        )


async def _send_events(websocket: WebSocket, events: list[ServerEvent]) -> None:
    for event in events:
        await websocket.send_text(event.model_dump_json())
