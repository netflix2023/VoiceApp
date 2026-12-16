import asyncio
from pathlib import Path
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from fastapi.testclient import TestClient
from pipecat.audio.filters.rnnoise_filter import RNNoiseFilter
from pipecat.frames.frames import (
    BotStartedSpeakingFrame,
    BotStoppedSpeakingFrame,
    Frame,
    InterimTranscriptionFrame,
    InterruptionFrame,
    LLMMessagesAppendFrame,
    LLMFullResponseEndFrame,
    LLMTextFrame,
    OutputAudioRawFrame,
    OutputTransportMessageUrgentFrame,
    TTSUpdateSettingsFrame,
    TranscriptionFrame,
    UserStartedSpeakingFrame,
    UserStoppedSpeakingFrame,
)
from pipecat.pipeline.task import PipelineTask
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor
from pipecat.services.deepgram.tts import DeepgramTTSService
from starlette.websockets import WebSocketDisconnect

from config.loader import AppConfig, load_config
from voice.pipeline import (
    SessionBridgeProcessor,
    VoiceAppFrameSerializer,
    VoicePipelineFactory,
)
from voice.protocol import (
    FRAME_BYTES,
    SAMPLE_RATE,
    AudioCue,
    OperatingMode,
    ServerEventType,
    SessionState,
)
from voice.server import create_app
from voice.session import VoiceSessionManager

CONFIG_PATH = Path(__file__).resolve().parent.parent / "config" / "models.yaml"


class PassthroughProcessor(FrameProcessor):
    """Minimal dummy FrameProcessor for offline pipeline tests."""

    async def process_frame(self, frame: Frame, direction: FrameDirection) -> None:
        await super().process_frame(frame, direction)
        await self.push_frame(frame, direction)


@pytest.fixture
def app_config() -> AppConfig:
    return load_config(CONFIG_PATH)


def test_models_yaml_has_deepgram_aura_2_and_approved_voices(
    app_config: AppConfig, monkeypatch: pytest.MonkeyPatch
) -> None:
    assert app_config.tts.provider == "deepgram"
    assert app_config.tts.model == "aura-2"
    assert app_config.tts.encoding == "linear16"
    assert app_config.tts.sample_rate == 16000
    assert app_config.get_voice("assistant").name == "Thalia"
    assert app_config.get_voice("assistant").provider_voice_id == "aura-2-thalia-en"
    assert app_config.get_voice("coach").name == "Orion"
    assert app_config.get_voice("coach").provider_voice_id == "aura-2-orion-en"
    assert app_config.get_voice("concise_ops").name == "Apollo"
    assert app_config.get_voice("concise_ops").provider_voice_id == "aura-2-apollo-en"

    monkeypatch.setenv("DEEPGRAM_API_KEY", "test-dg-key")
    tts = VoicePipelineFactory._default_tts_factory(app_config, "aura-2-thalia-en")
    assert isinstance(tts, DeepgramTTSService)


def test_build_task_with_mocked_processors(app_config: AppConfig) -> None:
    mock_ws = MagicMock()
    session = VoiceSessionManager(app_config)

    factory = VoicePipelineFactory(
        config=app_config,
        stt_factory=lambda _cfg: PassthroughProcessor(),
        llm_factory=lambda _cfg: PassthroughProcessor(),
        tts_factory=lambda _cfg, _voice: PassthroughProcessor(),
    )
    task = factory.build_task(mock_ws, session)

    assert isinstance(task, PipelineTask)
    assert factory.allow_interruptions is True


@pytest.mark.asyncio
async def test_switch_voice_pushes_tts_update_frame(app_config: AppConfig) -> None:
    mock_ws = MagicMock()
    session = VoiceSessionManager(app_config)

    factory = VoicePipelineFactory(
        config=app_config,
        stt_factory=lambda _cfg: PassthroughProcessor(),
        llm_factory=lambda _cfg: PassthroughProcessor(),
        tts_factory=lambda _cfg, _voice: PassthroughProcessor(),
    )
    task = factory.build_task(mock_ws, session)
    task.queue_frame = AsyncMock()

    await factory.switch_voice("coach")

    assert session.voice_id == "coach"
    task.queue_frame.assert_awaited_once()
    pushed_frame = task.queue_frame.call_args.args[0]
    assert isinstance(pushed_frame, TTSUpdateSettingsFrame)
    assert pushed_frame.settings["voice"] == "aura-2-orion-en"

    with pytest.raises(ValueError, match="Unknown voice profile"):
        await factory.switch_voice("does_not_exist")


@pytest.mark.asyncio
async def test_session_bridge_emits_clear_audio_on_barge_in_and_done_cue(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.mode = OperatingMode.CONVERSATION
    session.state = SessionState.LISTENING

    emitted: list[dict[str, Any]] = []
    bridge = SessionBridgeProcessor(session=session)

    async def capture_push(
        frame: Frame, direction: FrameDirection = FrameDirection.DOWNSTREAM
    ) -> None:
        if isinstance(frame, OutputTransportMessageUrgentFrame) and isinstance(
            frame.message, dict
        ):
            emitted.append(frame.message)

    bridge.push_frame = capture_push  # type: ignore[method-assign]

    # Bot starts speaking -> THINKING -> SPEAKING
    await bridge.process_frame(BotStartedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    assert session.state == SessionState.SPEAKING
    assert emitted[-1]["type"] == ServerEventType.STATE_CHANGED
    assert emitted[-1]["payload"]["state"] == SessionState.SPEAKING

    # Barge-in via UserStartedSpeakingFrame while SPEAKING -> CLEAR_AUDIO + LISTENING
    emitted.clear()
    await bridge.process_frame(UserStartedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    assert session.state == SessionState.LISTENING
    event_types = [evt["type"] for evt in emitted]
    assert event_types == [
        ServerEventType.CLEAR_AUDIO,
        ServerEventType.STATE_CHANGED,
        ServerEventType.PLAY_CUE,
    ]
    assert emitted[2]["payload"]["cue"] == AudioCue.LISTENING

    # Bot speaks again then stops normally -> DONE cue
    await bridge.process_frame(BotStartedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    emitted.clear()
    await bridge.process_frame(BotStoppedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    assert session.state == SessionState.LISTENING
    assert [evt["type"] for evt in emitted] == [
        ServerEventType.STATE_CHANGED,
        ServerEventType.PLAY_CUE,
    ]
    assert emitted[1]["payload"]["cue"] == AudioCue.DONE


@pytest.mark.asyncio
async def test_serializer_round_trip_raw_pcm_and_json_events(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.state = SessionState.LISTENING
    serializer = VoiceAppFrameSerializer(session=session)

    pcm_in = b"\x02\x00" * (FRAME_BYTES // 2)
    frame = await serializer.deserialize(pcm_in)
    assert frame is not None
    assert frame.audio == pcm_in
    assert frame.sample_rate == SAMPLE_RATE

    out_bytes = await serializer.serialize(
        OutputAudioRawFrame(audio=pcm_in, sample_rate=SAMPLE_RATE, num_channels=1)
    )
    assert out_bytes == pcm_in

    out_json = await serializer.serialize(
        OutputTransportMessageUrgentFrame(
            message={"type": "CLEAR_AUDIO", "id": None, "payload": {}}
        )
    )
    assert isinstance(out_json, str)
    assert '"CLEAR_AUDIO"' in out_json


def test_ws_closes_after_more_than_10_consecutive_malformed_frames(
    app_config: AppConfig,
) -> None:
    app = create_app(app_config)
    client = TestClient(app)

    with client.websocket_connect("/ws/voice") as ws:
        # First 10 malformed frames return ERROR without disconnecting
        for _ in range(10):
            ws.send_text("{malformed")
            err = ws.receive_json()
            assert err["type"] == ServerEventType.ERROR

        # 11th consecutive malformed frame emits final ERROR then closes the WebSocket
        ws.send_text("{malformed")
        err = ws.receive_json()
        assert err["type"] == ServerEventType.ERROR
        with pytest.raises(WebSocketDisconnect):
            ws.receive_json()


def test_rnnoise_audio_filter_enabled_disabled_and_fallback(
    app_config: AppConfig, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    assert app_config.audio.noise_suppression is True
    assert app_config.audio.vad.confidence == 0.7

    factory = VoicePipelineFactory(config=app_config)
    audio_filter = factory.create_audio_in_filter()
    assert isinstance(audio_filter, RNNoiseFilter)

    # Disabled toggle returns None cleanly
    disabled_cfg = app_config.model_copy(
        update={"audio": app_config.audio.model_copy(update={"noise_suppression": False})}
    )
    assert VoicePipelineFactory(config=disabled_cfg).create_audio_in_filter() is None

    # Missing native RNNoise binary falls back to None with a warning log
    import pipecat.audio.filters.rnnoise_filter as rn_mod

    monkeypatch.setattr(rn_mod, "RNNoise", None)
    with caplog.at_level("WARNING"):
        fallback = factory.create_audio_in_filter()
    assert fallback is None
    assert "RNNoise" in caplog.text


@pytest.mark.asyncio
async def test_session_bridge_emits_thinking_status_on_user_stopped_speaking(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.state = SessionState.LISTENING
    emitted: list[dict[str, Any]] = []
    bridge = SessionBridgeProcessor(session=session)

    async def capture_push(
        frame: Frame, direction: FrameDirection = FrameDirection.DOWNSTREAM
    ) -> None:
        if isinstance(frame, OutputTransportMessageUrgentFrame) and isinstance(
            frame.message, dict
        ):
            emitted.append(frame.message)

    bridge.push_frame = capture_push  # type: ignore[method-assign]

    await bridge.process_frame(UserStoppedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    assert session.state == SessionState.THINKING
    assert [evt["type"] for evt in emitted] == [
        ServerEventType.STATE_CHANGED,
        ServerEventType.PLAY_CUE,
        ServerEventType.THINKING_STATUS,
    ]
    assert emitted[2]["type"] == ServerEventType.THINKING_STATUS
    assert emitted[2]["type"] == "thinking.status"
    assert emitted[2]["payload"]["summary"] == "Processing request..."


@pytest.mark.asyncio
async def test_serializer_gates_idle_and_silent_audio_and_handles_text_input(
    app_config: AppConfig,
) -> None:
    emitted: list[dict[str, Any]] = []

    async def collect(events: list[Any]) -> None:
        for e in events:
            emitted.append(e.model_dump(mode="json"))

    session = VoiceSessionManager(app_config)
    serializer = VoiceAppFrameSerializer(session=session, on_events=collect)
    pcm = b"\x03\x00" * (FRAME_BYTES // 2)

    # PCM dropped when IDLE (prevents background audio reaching STT)
    assert await serializer.deserialize(pcm) is None

    # PCM forwarded once LISTENING
    session.state = SessionState.LISTENING
    assert await serializer.deserialize(pcm) is not None

    # Switch to SILENT mode: drops both uplink PCM and downlink TTS audio
    await serializer.deserialize('{"type":"mode.set","payload":{"mode":"silent"}}')
    assert session.mode == OperatingMode.SILENT
    assert await serializer.deserialize(pcm) is None
    assert (
        await serializer.serialize(
            OutputAudioRawFrame(audio=pcm, sample_rate=SAMPLE_RATE, num_channels=1)
        )
        is None
    )

    # text.input emits user transcript.final and injects LLMMessagesAppendFrame
    emitted.clear()
    frame = await serializer.deserialize('{"type":"text.input","payload":{"text":"Ping agent"}}')
    assert isinstance(frame, LLMMessagesAppendFrame)
    assert frame.run_llm is True
    assert any(
        e["type"] == "transcript.final" and e["payload"] == {"role": "user", "text": "Ping agent"}
        for e in emitted
    )


@pytest.mark.asyncio
async def test_session_bridge_emits_transcripts_and_silent_completion(
    app_config: AppConfig,
) -> None:
    session = VoiceSessionManager(app_config)
    session.mode = OperatingMode.SILENT
    session.state = SessionState.THINKING

    emitted: list[dict[str, Any]] = []
    bridge = SessionBridgeProcessor(session=session)

    async def capture_push(
        frame: Frame, direction: FrameDirection = FrameDirection.DOWNSTREAM
    ) -> None:
        if isinstance(frame, OutputTransportMessageUrgentFrame) and isinstance(
            frame.message, dict
        ):
            emitted.append(frame.message)

    bridge.push_frame = capture_push  # type: ignore[method-assign]

    await bridge.process_frame(
        InterimTranscriptionFrame(text="hel", user_id="u1", timestamp="0"),
        FrameDirection.DOWNSTREAM,
    )
    await bridge.process_frame(
        TranscriptionFrame(text="hello", user_id="u1", timestamp="1"),
        FrameDirection.DOWNSTREAM,
    )
    await bridge.process_frame(LLMTextFrame(text="Hi "), FrameDirection.DOWNSTREAM)
    await bridge.process_frame(LLMTextFrame(text="Neftali"), FrameDirection.DOWNSTREAM)
    await bridge.process_frame(BotStartedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    await bridge.process_frame(BotStoppedSpeakingFrame(), FrameDirection.DOWNSTREAM)
    await bridge.process_frame(LLMFullResponseEndFrame(), FrameDirection.DOWNSTREAM)

    assert session.state == SessionState.IDLE
    types = [e["type"] for e in emitted]
    assert "cue.play" not in types
    assert "transcript.partial" in types
    assert {"type": "transcript.final", "id": None, "payload": {"role": "user", "text": "hello"}} in emitted
    assert {"type": "transcript.final", "id": None, "payload": {"role": "assistant", "text": "Hi Neftali"}} in emitted
    assert emitted[-1]["type"] == "state.changed"
    assert emitted[-1]["payload"]["state"] == "idle"


def test_build_task_isolates_context_and_avoids_duplicate_idle_hydration(
    app_config: AppConfig,
) -> None:
    memory_store = MagicMock()
    memory_store.recall.return_value = []
    memory_store.get_recent_turns.return_value = []

    factory = VoicePipelineFactory(
        config=app_config,
        stt_factory=lambda _cfg: PassthroughProcessor(),
        llm_factory=lambda _cfg: PassthroughProcessor(),
        tts_factory=lambda _cfg, _voice: PassthroughProcessor(),
        memory_store=memory_store,
    )
    mock_ws = MagicMock()
    s1 = VoiceSessionManager(app_config)
    s2 = VoiceSessionManager(app_config)

    # IDLE connections wait until SESSION_START/WAKE_TRIGGERED before querying memory
    factory.build_task(mock_ws, s1)
    ctx1 = factory.active_context
    factory.build_task(mock_ws, s2)
    ctx2 = factory.active_context

    assert ctx1 is not ctx2
    assert memory_store.recall.call_count == 0
