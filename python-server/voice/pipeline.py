import json
import logging
import os
from collections.abc import Awaitable, Callable

from fastapi import WebSocket
from pipecat.audio.filters.base_audio_filter import BaseAudioFilter
from pipecat.audio.vad.silero import SileroVADAnalyzer
from pipecat.audio.vad.vad_analyzer import VADParams
from pipecat.frames.frames import (
    BotStartedSpeakingFrame,
    BotStoppedSpeakingFrame,
    EndFrame,
    Frame,
    InputAudioRawFrame,
    InterruptionFrame,
    LLMTextFrame,
    OutputAudioRawFrame,
    OutputTransportMessageFrame,
    OutputTransportMessageUrgentFrame,
    TTSUpdateSettingsFrame,
    TranscriptionFrame,
    UserStartedSpeakingFrame,
    UserStoppedSpeakingFrame,
)
from pipecat.pipeline.pipeline import Pipeline
from pipecat.pipeline.task import PipelineParams, PipelineTask
from pipecat.processors.aggregators.llm_context import LLMContext
from pipecat.processors.aggregators.llm_response_universal import (
    LLMContextAggregatorPair,
    LLMUserAggregatorParams,
)
from pipecat.processors.frame_processor import FrameDirection, FrameProcessor
from pipecat.serializers.base_serializer import FrameSerializer
from pipecat.services.deepgram.stt import DeepgramSTTService, LiveOptions
from pipecat.services.deepgram.tts import DeepgramTTSService
from pipecat.services.openai.llm import OpenAILLMService
from pipecat.transports.websocket.fastapi import (
    FastAPIWebsocketParams,
    FastAPIWebsocketTransport,
)
from pydantic import ValidationError

from agent.memory import MemoryHit, MemoryStore
from config.loader import AppConfig
from voice.protocol import (
    CHANNELS,
    FRAME_BYTES,
    SAMPLE_RATE,
    AudioCue,
    ClientEvent,
    ClientEventType,
    ServerEvent,
    ServerEventType,
    SessionState,
)
from voice.session import VoiceSessionManager

logger = logging.getLogger(__name__)

SttFactory = Callable[[AppConfig], FrameProcessor]
LlmFactory = Callable[[AppConfig], FrameProcessor]
TtsFactory = Callable[[AppConfig, str], FrameProcessor]
EventEmitter = Callable[[list[ServerEvent]], Awaitable[None]]


class VoiceAppFrameSerializer(FrameSerializer):
    """Serializes raw 16 kHz PCM binary frames and JSON control events on /ws/voice."""

    def __init__(
        self,
        session: VoiceSessionManager,
        on_events: EventEmitter | None = None,
        on_fatal_error: Callable[[], Awaitable[None]] | None = None,
        on_session_activated: Callable[[], Awaitable[list[ServerEvent]]] | None = None,
    ) -> None:
        super().__init__(
            FrameSerializer.InputParams(
                audio_in_sample_rate=SAMPLE_RATE,
                audio_out_sample_rate=SAMPLE_RATE,
            )
        )
        self._session = session
        self._on_events = on_events
        self._on_fatal_error = on_fatal_error
        self._on_session_activated = on_session_activated

    async def serialize(self, frame: Frame) -> str | bytes | None:
        if self.should_ignore_frame(frame):
            return None
        if isinstance(frame, OutputAudioRawFrame):
            return await self._resample_audio_out(frame)
        if isinstance(
            frame, (OutputTransportMessageFrame, OutputTransportMessageUrgentFrame)
        ):
            if isinstance(frame.message, dict):
                return json.dumps(frame.message)
            return str(frame.message)
        return None

    async def deserialize(self, data: str | bytes) -> Frame | None:
        if isinstance(data, bytes):
            try:
                events = self._session.handle_audio_frame(data)
                self._session.reset_errors()
                if events and self._on_events is not None:
                    await self._on_events(events)
                return InputAudioRawFrame(
                    audio=data, sample_rate=SAMPLE_RATE, num_channels=CHANNELS
                )
            except ValueError as exc:
                await self._handle_error("INVALID_AUDIO_FRAME", str(exc))
                return None

        try:
            payload = json.loads(data)
            event = ClientEvent.model_validate(payload)
            events = self._session.handle_client_event(event)
            self._session.reset_errors()
        except (json.JSONDecodeError, ValidationError, ValueError) as exc:
            await self._handle_error("INVALID_EVENT", str(exc))
            return None

        if events and self._on_events is not None:
            await self._on_events(events)

        if (
            event.type in {ClientEventType.SESSION_START, ClientEventType.WAKE_TRIGGERED}
            and self._on_session_activated is not None
        ):
            memory_events = await self._on_session_activated()
            if memory_events and self._on_events is not None:
                await self._on_events(memory_events)

        if event.type == ClientEventType.BARGE_IN:
            return InterruptionFrame()
        if event.type == ClientEventType.SET_VOICE:
            profile = self._session.config.get_voice(self._session.voice_id)
            return TTSUpdateSettingsFrame(
                settings={"voice": profile.provider_voice_id}
            )
        if event.type == ClientEventType.SESSION_END:
            return EndFrame()
        return None

    async def _handle_error(self, code: str, message: str) -> None:
        should_close = self._session.record_error()
        if self._on_events is not None:
            await self._on_events(
                [
                    ServerEvent(
                        type=ServerEventType.ERROR,
                        payload={"code": code, "message": message},
                    )
                ]
            )
        if should_close and self._on_fatal_error is not None:
            await self._on_fatal_error()


class SessionBridgeProcessor(FrameProcessor):
    """Synchronizes Pipecat frames with VoiceSessionManager and optional MemoryStore."""

    def __init__(
        self,
        session: VoiceSessionManager,
        memory_store: MemoryStore | None = None,
    ) -> None:
        super().__init__()
        self._session = session
        self._memory_store = memory_store
        self._assistant_buffer: list[str] = []

    async def process_frame(self, frame: Frame, direction: FrameDirection) -> None:
        await super().process_frame(frame, direction)

        if isinstance(frame, TranscriptionFrame) and frame.text.strip():
            self._session.record_user_activity()
            if self._memory_store is not None:
                self._memory_store.append_turn(
                    self._session.session_id, "user", frame.text.strip()
                )
        elif isinstance(frame, LLMTextFrame) and frame.text:
            self._assistant_buffer.append(frame.text)
        elif isinstance(frame, UserStoppedSpeakingFrame):
            self._session.record_user_activity()
            await self._emit_user_stopped()
        elif isinstance(frame, BotStartedSpeakingFrame):
            await self._emit_bot_started()
        elif isinstance(frame, (UserStartedSpeakingFrame, InterruptionFrame)):
            self._session.record_user_activity()
            self._flush_assistant_turn(truncated=True)
            await self._emit_barge_in_if_speaking()
        elif isinstance(frame, BotStoppedSpeakingFrame):
            self._flush_assistant_turn(truncated=False)
            await self._emit_bot_stopped()

        await self.push_frame(frame, direction)

    def _flush_assistant_turn(self, truncated: bool) -> None:
        text = "".join(self._assistant_buffer).strip()
        self._assistant_buffer.clear()
        if text and self._memory_store is not None:
            self._memory_store.append_turn(
                self._session.session_id, "assistant", text, truncated=truncated
            )

    async def _emit_user_stopped(self) -> None:
        if self._session.state != SessionState.LISTENING:
            return
        events = self._session.handle_client_event(
            ClientEvent(type=ClientEventType.END_OF_UTTERANCE)
        )
        events.append(
            ServerEvent(
                type=ServerEventType.THINKING_STATUS,
                payload={"summary": "Processing request..."},
            )
        )
        await self._push_events(events)

    async def _emit_bot_started(self) -> None:
        if self._session.state == SessionState.LISTENING:
            self._session.handle_client_event(
                ClientEvent(type=ClientEventType.END_OF_UTTERANCE)
            )
        if self._session.state == SessionState.THINKING:
            events = self._session.start_speaking()
            await self._push_events(events)

    async def _emit_barge_in_if_speaking(self) -> None:
        if self._session.state != SessionState.SPEAKING:
            return
        events = self._session.handle_client_event(
            ClientEvent(type=ClientEventType.BARGE_IN)
        )
        await self._push_events(events)

    async def _emit_bot_stopped(self) -> None:
        if self._session.state != SessionState.SPEAKING:
            return
        events = self._session.finish_speaking()
        events.append(
            ServerEvent(
                type=ServerEventType.PLAY_CUE,
                payload={"cue": AudioCue.DONE},
            )
        )
        await self._push_events(events)

    async def _push_events(self, events: list[ServerEvent]) -> None:
        for event in events:
            await self.push_frame(
                OutputTransportMessageUrgentFrame(message=event.model_dump(mode="json")),
                FrameDirection.DOWNSTREAM,
            )


class VoicePipelineFactory:
    """Builds and controls Pipecat voice pipelines for /ws/voice sessions."""

    def __init__(
        self,
        config: AppConfig,
        stt_factory: SttFactory | None = None,
        llm_factory: LlmFactory | None = None,
        tts_factory: TtsFactory | None = None,
        allow_interruptions: bool = True,
        memory_store: MemoryStore | None = None,
    ) -> None:
        self.config = config
        self.allow_interruptions = allow_interruptions
        self.memory_store = memory_store
        self._stt_factory = stt_factory or self._default_stt_factory
        self._llm_factory = llm_factory or self._default_llm_factory
        self._tts_factory = tts_factory or self._default_tts_factory
        self._active_task: PipelineTask | None = None
        self._active_session: VoiceSessionManager | None = None
        self.active_context: LLMContext | None = None

    def has_credentials(self) -> bool:
        """Return True if STT, LLM, and TTS API keys are present in environment."""
        required_vars = (
            self.config.stt.api_key_env,
            self.config.llm.api_key_env,
            self.config.tts.api_key_env,
        )
        return all(bool(os.getenv(var)) for var in required_vars)

    def create_audio_in_filter(self) -> BaseAudioFilter | None:
        """Build CPU RNNoise filter when enabled, or gracefully fall back to None."""
        if not self.config.audio.noise_suppression:
            return None
        try:
            from pipecat.audio.filters import rnnoise_filter

            if rnnoise_filter.RNNoise is None:
                logger.warning(
                    "RNNoise native library unavailable; falling back to unfiltered audio."
                )
                return None
            return rnnoise_filter.RNNoiseFilter()
        except Exception as exc:
            logger.warning(
                "Failed to initialize RNNoiseFilter (%s); falling back to unfiltered audio.",
                exc,
            )
            return None

    def build_task(
        self, ws: WebSocket, session: VoiceSessionManager
    ) -> PipelineTask:
        """Assemble the Pipecat PipelineTask for one WebSocket voice connection."""
        async def emit_events(events: list[ServerEvent]) -> None:
            for evt in events:
                await ws.send_text(evt.model_dump_json())

        async def close_on_errors() -> None:
            await ws.close(code=1008)

        async def activate_memory() -> list[ServerEvent]:
            return await self.hydrate_session_memory(session)

        serializer = VoiceAppFrameSerializer(
            session=session,
            on_events=emit_events,
            on_fatal_error=close_on_errors,
            on_session_activated=activate_memory,
        )
        audio_in_filter = self.create_audio_in_filter()
        transport = FastAPIWebsocketTransport(
            websocket=ws,
            params=FastAPIWebsocketParams(
                audio_in_enabled=True,
                audio_in_sample_rate=SAMPLE_RATE,
                audio_in_channels=CHANNELS,
                audio_in_filter=audio_in_filter,
                audio_out_enabled=True,
                audio_out_sample_rate=SAMPLE_RATE,
                audio_out_channels=CHANNELS,
                fixed_audio_packet_size=FRAME_BYTES,
                add_wav_header=False,
                serializer=serializer,
            ),
        )

        stt = self._stt_factory(self.config)
        llm = self._llm_factory(self.config)
        profile = self.config.get_voice(session.voice_id)
        tts = self._tts_factory(self.config, profile.provider_voice_id)

        vad = SileroVADAnalyzer(
            params=VADParams(
                confidence=self.config.audio.vad.confidence,
                start_secs=self.config.audio.vad.start_secs,
                stop_secs=self.config.audio.vad.stop_secs,
            )
        )
        context = LLMContext(
            messages=[
                {
                    "role": "system",
                    "content": self.config.llm.system_prompt,
                }
            ]
        )
        self.active_context = context
        self._hydrate_context_sync(session, context, recall_query="user preferences")
        aggregator = LLMContextAggregatorPair(
            context,
            user_params=LLMUserAggregatorParams(vad_analyzer=vad),
        )
        bridge = SessionBridgeProcessor(
            session=session, memory_store=self.memory_store
        )

        pipeline = Pipeline(
            [
                transport.input(),
                stt,
                aggregator.user(),
                llm,
                tts,
                bridge,
                transport.output(),
                aggregator.assistant(),
            ]
        )
        task = PipelineTask(
            pipeline,
            params=PipelineParams(
                audio_in_sample_rate=SAMPLE_RATE,
                audio_out_sample_rate=SAMPLE_RATE,
            ),
        )
        self._active_task = task
        self._active_session = session
        return task

    async def hydrate_session_memory(
        self,
        session: VoiceSessionManager,
        recall_query: str = "user preferences and context",
    ) -> list[ServerEvent]:
        """Rehydrate SQLite recent turns + Pinecone memories into active_context."""
        if self.memory_store is None or self.active_context is None:
            return []
        hits = self._hydrate_context_sync(
            session, self.active_context, recall_query=recall_query
        )
        if not hits:
            return []
        return [
            ServerEvent(
                type=ServerEventType.THINKING_STATUS,
                payload={"summary": f"Recalled {len(hits)} memories from history."},
            )
        ]

    def _hydrate_context_sync(
        self,
        session: VoiceSessionManager,
        context: LLMContext,
        recall_query: str,
    ) -> list[MemoryHit]:
        if self.memory_store is None:
            return []
        hits = self.memory_store.recall(
            recall_query, top_k=self.config.memory.top_k
        )
        system_content = self.config.llm.system_prompt
        if hits:
            bullets = "\n".join(f"- {h.text}" for h in hits)
            system_content = f"{system_content}\n\nRecalled memory:\n{bullets}"
        recent = self.memory_store.get_recent_turns(
            session.session_id,
            limit=10,
            max_age_minutes=self.config.memory.resume_window_minutes,
        )
        context.set_messages(
            [{"role": "system", "content": system_content}, *recent]
        )
        return hits

    async def switch_voice(self, voice_id: str) -> None:
        """Update the active session and TTS processor voice at runtime."""
        profile = self.config.get_voice(voice_id)
        if self._active_session is not None:
            self._active_session.voice_id = profile.id
        if self._active_task is not None:
            await self._active_task.queue_frame(
                TTSUpdateSettingsFrame(settings={"voice": profile.provider_voice_id})
            )

    @staticmethod
    def _default_stt_factory(config: AppConfig) -> FrameProcessor:
        return DeepgramSTTService(
            api_key=os.getenv(config.stt.api_key_env, ""),
            sample_rate=config.stt.sample_rate,
            live_options=LiveOptions(
                model=config.stt.model,
                language=config.stt.language,
                encoding="linear16",
                sample_rate=config.stt.sample_rate,
                channels=CHANNELS,
            ),
        )

    @staticmethod
    def _default_llm_factory(config: AppConfig) -> FrameProcessor:
        extra: dict[str, str] = {}
        if config.llm.reasoning_effort:
            extra["reasoning_effort"] = config.llm.reasoning_effort
        return OpenAILLMService(
            api_key=os.getenv(config.llm.api_key_env, ""),
            base_url=config.llm.base_url,
            model=config.llm.model,
            params=OpenAILLMService.InputParams(
                temperature=config.llm.temperature,
                max_tokens=config.llm.max_tokens,
                extra=extra,
            ),
        )

    @staticmethod
    def _default_tts_factory(
        config: AppConfig, provider_voice_id: str
    ) -> FrameProcessor:
        return DeepgramTTSService(
            api_key=os.getenv(config.tts.api_key_env, ""),
            sample_rate=config.tts.sample_rate,
            encoding=config.tts.encoding,
            settings=DeepgramTTSService.Settings(voice=provider_voice_id),
        )
